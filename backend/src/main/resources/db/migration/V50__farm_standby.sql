ALTER TABLE farm_execution
    ADD COLUMN standby_epoch bigint NOT NULL DEFAULT 0,
    ADD COLUMN standby_phase varchar(16),
    ADD COLUMN standby_since timestamptz,
    ADD COLUMN standby_until timestamptz,
    ADD COLUMN standby_contact timestamptz;
ALTER TABLE farm_execution ADD COLUMN standby_heartbeat timestamptz, ADD COLUMN standby_sync timestamptz;
ALTER TABLE farm_execution ADD COLUMN standby_water_ready boolean NOT NULL DEFAULT false;

ALTER TABLE device_state_last ADD COLUMN direct_pump_at timestamp, ADD COLUMN direct_pump_status varchar(16),
    ADD COLUMN direct_broker_route varchar(16), ADD COLUMN direct_policy_revision bigint;

ALTER TABLE pump_watering_sessions ADD COLUMN handover_pending_s integer;
CREATE TABLE farm_water_intents (
    farm_id integer NOT NULL, generation uuid NOT NULL, route text NOT NULL, channel_key text NOT NULL,
    start_at timestamp NOT NULL, payload jsonb NOT NULL,
    PRIMARY KEY (farm_id,generation,route,channel_key)
);

-- Snimok soderzhit tolko kanaly etoj fermy i stabilnye identifikatory zon.
CREATE FUNCTION gh_standby_runtime(f integer) RETURNS jsonb
LANGUAGE sql STABLE AS $$
WITH farm AS (SELECT id,user_id FROM automation_rooms WHERE id=f),
routes AS (SELECT topic_base FROM farm_execution_targets WHERE farm_id=f AND NOT local_only),
water AS (
 SELECT w.*,coalesce(z.base_topic,'gh/dev/'||d.device_id) AS route
 FROM pump_watering_sessions w
 LEFT JOIN devices d ON d.id=w.device_id
 LEFT JOIN zigbee_coordinators z ON z.id=w.zigbee_coordinator_id
 JOIN farm ON coalesce(d.user_id,z.user_id)=farm.user_id
 WHERE coalesce(z.base_topic,'gh/dev/'||d.device_id) IN (SELECT topic_base FROM routes)
), recent AS (
 SELECT w.* FROM water w WHERE w.finished_at IS NULL OR w.finished_at>=current_timestamp-interval '8 days'
 UNION
 (SELECT DISTINCT ON (route,zigbee_ieee_address,zigbee_property,channel) w.* FROM water w
  ORDER BY route,zigbee_ieee_address,zigbee_property,channel,finished_at DESC NULLS FIRST)
), rules AS (
 SELECT r.* FROM automation_rules r JOIN farm ON r.user_id=farm.user_id
 WHERE (r.definition_json::jsonb->>'scopeType'='ROOM' AND r.definition_json::jsonb->>'scopeId'=f::text)
 OR (r.definition_json::jsonb->>'scopeType'='BOX' AND EXISTS (SELECT 1 FROM automation_boxes b
     WHERE b.room_id=f AND b.id::text=r.definition_json::jsonb->>'scopeId'))
), slots AS (
 SELECT r.*,z.public_id FROM automation_resource_bindings r JOIN zigbee_coordinators z ON z.id=r.zigbee_coordinator_id
 JOIN farm ON z.user_id=farm.user_id WHERE z.base_topic IN (SELECT topic_base FROM routes) AND
 ((r.scope_type='ROOM' AND r.scope_id=f) OR (r.scope_type='BOX' AND EXISTS(SELECT 1 FROM automation_boxes b WHERE b.room_id=f AND b.id=r.scope_id)))
)
SELECT jsonb_build_object('v',1,'water',coalesce((SELECT jsonb_agg(jsonb_build_object(
 'route',w.route,'ieee',w.zigbee_ieee_address,'property',w.zigbee_property,'channel',w.channel,
 'on',w.zigbee_on_value,'off',w.zigbee_off_value,'start',w.started_at,'end',w.finished_at,
 'command',w.last_command_at,'phaseStart',w.phase_started_at,'phase',w.phase,'source',w.source,'mode',w.mode,'seconds',w.active_duration_s,
 'pending',coalesce(w.handover_pending_s,CASE WHEN w.phase='running' THEN greatest(0,least(
       CASE WHEN w.pulse_enabled THEN w.pulse_run_s ELSE coalesce(w.planned_duration_s,w.max_active_duration_s) END,coalesce(w.planned_duration_s,w.max_active_duration_s)-w.active_duration_s)) ELSE 0 END),
 'duration',w.planned_duration_s,'maximum',w.max_active_duration_s,'pulse',w.pulse_enabled,'pulseRun',w.pulse_run_s,
 'pulsePause',w.pulse_pause_s,'confirmed',w.run_confirmed_at,'key',w.execution_key,
 'keyZone',(SELECT farm_link_id FROM automation_boxes b WHERE b.room_id=f AND split_part(w.execution_key,':',1)='watering' AND b.id::text=split_part(w.execution_key,':',2)),
 'zones',(SELECT coalesce(jsonb_agg(b.farm_link_id),'[]') FROM pump_watering_session_boxes wb JOIN automation_boxes b ON b.id=wb.box_id AND b.room_id=f WHERE wb.session_id=w.id))) FROM recent w),'[]') || coalesce((SELECT jsonb_agg(i.payload)
   FROM farm_water_intents i JOIN farm_execution fx ON fx.farm_id=f AND fx.generation=i.generation
   WHERE i.farm_id=f AND i.route IN (SELECT topic_base FROM routes) AND NOT EXISTS (
   SELECT 1 FROM water w WHERE w.route=i.route AND w.started_at=i.start_at AND
      w.zigbee_ieee_address IS NOT DISTINCT FROM i.payload->>'ieee' AND w.zigbee_property IS NOT DISTINCT FROM i.payload->>'property')),'[]'),
 'rules',coalesce((SELECT jsonb_agg(jsonb_build_object('id',r.id,'revision',r.revision,'runtime',r.runtime_json::jsonb,
 'runs',(SELECT coalesce(jsonb_agg(jsonb_build_object('key',rr.trigger_key,'id',rr.id,'created',rr.created_at,'status',rr.status,'step',rr.step_index,'next',rr.next_at,
           'fingerprint',rr.binding_fingerprint,'result',rr.result_json::jsonb)),'[]')
          FROM automation_rule_runs rr WHERE rr.rule_id=r.id AND rr.revision=r.revision AND
             (rr.created_at>=current_timestamp-interval '8 days' OR rr.status IN ('waiting','dispatching'))))) FROM rules r),'[]'),
 'holds',coalesce((SELECT jsonb_agg(jsonb_build_object('coordinator',s.public_id,'ieee',s.zigbee_ieee_address,'property',s.command_property,
 'role',s.role,'scope',CASE WHEN s.scope_type='ROOM' THEN 'farm' ELSE (SELECT b.farm_link_id::text FROM automation_boxes b WHERE b.id=s.scope_id) END,
 'id',d.id,'requested',d.requested_at,'until',d.expires_at,'value',d.value_json::jsonb,
 'source',d.source_id,'revision',d.revision,'priority',d.priority,'duration',d.duration_seconds,'confirmed',d.confirmed_at))
 FROM automation_control_demands d JOIN slots s ON s.id=d.resource_id
 WHERE d.source_type='manual' AND d.confirmed_at IS NOT NULL AND d.expires_at>current_timestamp
 AND d.status IN ('active','blocked')),'[]')) FROM farm;
$$;

-- Peredaem vypolnennye cikly po fizicheskomu kanalu i vremeni starta.
CREATE FUNCTION gh_apply_standby(f integer, book jsonb) RETURNS boolean
LANGUAGE plpgsql AS $$
DECLARE
    merge_since timestamp;
    owner_id integer; w jsonb; rr jsonb; run jsonb; h jsonb; bind record;
    serial text; coord integer; board integer; pump integer; target text; active_key text;
    cycle bigint; zone_id integer; ekey text; seen timestamp; demand_target text; fingerprint text; rid uuid;
BEGIN
    merge_since:=timezone('UTC',to_timestamp((book->>'localMergeSince')::double precision));
    SELECT user_id INTO STRICT owner_id FROM automation_rooms WHERE id=f;
    IF book IS NULL OR book->>'v' IS DISTINCT FROM '1'
       OR jsonb_typeof(book->'water') IS DISTINCT FROM 'array'
       OR jsonb_typeof(book->'rules') IS DISTINCT FROM 'array'
       OR jsonb_typeof(book->'holds') IS DISTINCT FROM 'array' OR pg_column_size(book)>2097152 THEN
       RAISE EXCEPTION 'Invalid standby checkpoint';
    END IF;
    UPDATE pump_watering_sessions w SET handover_pending_s=coalesce(w.handover_pending_s,CASE WHEN w.phase='running'
          THEN greatest(0,least(CASE WHEN w.pulse_enabled THEN w.pulse_run_s ELSE coalesce(w.planned_duration_s,w.max_active_duration_s) END,
              coalesce(w.planned_duration_s,w.max_active_duration_s)-w.active_duration_s)) ELSE 0 END),phase='handover'
      WHERE w.active_device_key IS NOT NULL AND w.finished_at IS NULL AND (EXISTS(SELECT 1 FROM devices d
         JOIN farm_execution_targets t ON t.topic_base='gh/dev/'||d.device_id WHERE d.id=w.device_id AND d.user_id=owner_id AND t.farm_id=f AND NOT t.local_only)
       OR EXISTS(SELECT 1 FROM zigbee_coordinators z JOIN farm_execution_targets t ON t.topic_base=z.base_topic
         WHERE z.id=w.zigbee_coordinator_id AND z.user_id=owner_id AND t.farm_id=f AND NOT t.local_only));
    FOR w IN SELECT value FROM jsonb_array_elements(book->'water') ORDER BY value->>'start' LOOP
        IF NOT EXISTS (SELECT 1 FROM farm_execution_targets WHERE farm_id=f AND topic_base=w->>'route' AND NOT local_only)
            THEN RAISE EXCEPTION 'Watering route outside farm'; END IF;
        coord:=NULL; board:=NULL; pump:=NULL; zone_id:=NULL;
        IF w->>'ieee' IS NULL THEN
            SELECT d.id,d.device_id,p.id INTO STRICT board,serial,pump FROM devices d JOIN pumps p ON p.device_id=d.id
              WHERE d.user_id=owner_id AND ('gh/dev/'||d.device_id)=w->>'route' AND coalesce(p.channel,0)=(w->>'channel')::integer;
            target:='native:'||pump; active_key:=serial;
        ELSE
            SELECT id INTO STRICT coord FROM zigbee_coordinators WHERE user_id=owner_id AND base_topic=w->>'route' AND archived_at IS NULL;
            IF NOT EXISTS(SELECT 1 FROM zigbee_device_snapshots WHERE coordinator_id=coord AND ieee_address=w->>'ieee')
                THEN RAISE EXCEPTION 'Unknown watering device'; END IF;
            target:='zigbee:'||coord||':'||(w->>'ieee')||':'||(w->>'property'); serial:=target; active_key:=target;
        END IF;
        seen:=(w->>'start')::timestamp;
        ekey:=w->>'key';
        IF split_part(ekey,':',1)='watering' THEN
            SELECT id INTO zone_id FROM automation_boxes WHERE room_id=f AND farm_link_id=(w->>'keyZone')::uuid;
            IF zone_id IS NULL THEN ekey:=NULL;
            ELSE ekey:='watering:'||zone_id||substr(ekey,length(split_part(ekey,':',2))+10); END IF;
        END IF;
        SELECT id INTO cycle FROM pump_watering_sessions WHERE executor_key=target AND started_at=seen AND
          (user_id=owner_id OR user_id IS NULL) ORDER BY id LIMIT 1 FOR UPDATE;
        IF cycle IS NULL THEN
            INSERT INTO pump_watering_sessions(pump_id,device_id,device_key,active_device_key,channel,user_id,source,mode,phase,
             planned_duration_s,max_active_duration_s,pulse_enabled,pulse_run_s,pulse_pause_s,active_duration_s,journal_eligible,
             started_at,phase_started_at,last_command_at,finished_at,updated_at,correlation_id,completion_reason,
             executor_type,executor_key,zigbee_coordinator_id,zigbee_ieee_address,zigbee_property,zigbee_on_value,zigbee_off_value,run_confirmed_at,execution_key,handover_pending_s)
            VALUES(pump,board,serial,CASE WHEN w->>'end' IS NULL THEN active_key END,(w->>'channel')::integer,owner_id,w->>'source',w->>'mode',
             CASE WHEN w->>'end' IS NULL THEN 'handover' ELSE w->>'phase' END,(w->>'duration')::integer,(w->>'maximum')::integer,
             coalesce((w->>'pulse')::boolean,false),(w->>'pulseRun')::integer,(w->>'pulsePause')::integer,(w->>'seconds')::integer,false,
             seen,coalesce((w->>'phaseStart')::timestamp,seen),(w->>'command')::timestamp,(w->>'end')::timestamp,
             timezone('UTC',clock_timestamp()),replace(gen_random_uuid()::text,'-',''),'executor_transfer',
             CASE WHEN coord IS NULL THEN 'NATIVE_PUMP' ELSE 'ZIGBEE_DEVICE' END,target,coord,w->>'ieee',w->>'property',w->>'on',w->>'off',
             (w->>'confirmed')::timestamp,ekey,greatest(0,(w->>'pending')::integer)) RETURNING id INTO cycle;
        ELSE
            UPDATE pump_watering_sessions SET
             phase=CASE WHEN w->>'end' IS NULL THEN 'handover' ELSE w->>'phase' END,
             active_device_key=CASE WHEN w->>'end' IS NULL THEN active_key END,
             handover_pending_s=greatest(0,(w->>'pending')::integer),
             active_duration_s=greatest(active_duration_s,(w->>'seconds')::integer),
             finished_at=(w->>'end')::timestamp,updated_at=timezone('UTC',clock_timestamp()),stopping_target_phase=NULL,
             completion_reason='executor_transfer' WHERE id=cycle AND finished_at IS NULL;
        END IF;
        INSERT INTO pump_watering_session_boxes(session_id,box_id,box_name,room_id,room_name)
         SELECT cycle,b.id,b.name,f,r.name FROM automation_boxes b JOIN automation_rooms r ON r.id=b.room_id
         WHERE b.room_id=f AND (w->'zones') ? b.farm_link_id::text ON CONFLICT DO NOTHING;
    END LOOP;
    FOR rr IN SELECT value FROM jsonb_array_elements(book->'rules') LOOP
        SELECT r.id INTO rid FROM automation_rules r WHERE r.id=(rr->>'id')::uuid AND r.user_id=owner_id
         AND r.revision=(rr->>'revision')::integer AND
           ((r.definition_json::jsonb->>'scopeType'='ROOM' AND r.definition_json::jsonb->>'scopeId'=f::text) OR
            (r.definition_json::jsonb->>'scopeType'='BOX' AND EXISTS (SELECT 1 FROM automation_boxes b
               WHERE b.room_id=f AND b.id::text=r.definition_json::jsonb->>'scopeId')));
        IF rid IS NULL THEN CONTINUE; END IF;
        UPDATE automation_rules SET runtime_json=(rr->'runtime')::text WHERE id=rid AND jsonb_typeof(rr->'runtime')='object';
        FOR run IN SELECT value FROM jsonb_array_elements(rr->'runs') LOOP
            INSERT INTO automation_rule_runs(id,rule_id,user_id,revision,trigger_key,definition_json,binding_fingerprint,status,step_index,
                    next_at,created_at,reason,result_json)
             SELECT (run->>'id')::uuid,r.id,r.user_id,r.revision,run->>'key',r.definition_json,coalesce(run->>'fingerprint',''),
                 CASE WHEN run->>'status'='dispatching' AND r.definition_json::jsonb->'actions'->((run->>'step')::int)->>'type' NOT IN ('water','set','hold')
                     THEN 'uncertain' ELSE run->>'status' END,coalesce((run->>'step')::int,0),
                 coalesce((run->>'next')::timestamp,(run->>'created')::timestamp),(run->>'created')::timestamp,
                 'Запуск учтён при передаче управления',coalesce((run->'result')::text,'[]')
             FROM automation_rules r WHERE r.id=rid
             ON CONFLICT(rule_id,trigger_key) DO UPDATE SET status=excluded.status,step_index=excluded.step_index,
                next_at=excluded.next_at,leased_until=NULL,lease_key=NULL,result_json=excluded.result_json,reason=excluded.reason
                WHERE automation_rule_runs.id=excluded.id AND automation_rule_runs.user_id=owner_id;
        END LOOP;
    END LOOP;
    -- Ruchnye uderzhaniya ogranicheny prezhnej rolju i fizicheskim kanalom.
    UPDATE automation_control_demands d SET status='released',reason='Удержание завершено прежним исполнителем'
      FROM automation_resource_bindings r,zigbee_coordinators z WHERE d.user_id=owner_id AND d.resource_id=r.id AND r.zigbee_coordinator_id=z.id
        AND z.user_id=owner_id AND EXISTS (SELECT 1 FROM farm_execution_targets t WHERE t.farm_id=f AND t.topic_base=z.base_topic AND NOT t.local_only)
        AND ((r.scope_type='ROOM' AND r.scope_id=f) OR (r.scope_type='BOX' AND EXISTS (SELECT 1 FROM automation_boxes b WHERE b.id=r.scope_id AND b.room_id=f)))
        AND d.source_type='manual' AND d.status IN ('active','pending','blocked') AND (merge_since IS NULL OR d.requested_at<merge_since) AND NOT EXISTS (
          SELECT 1 FROM jsonb_array_elements(book->'holds') AS keep(item) WHERE keep.item->>'id'=d.id::text);
    FOR h IN SELECT value FROM jsonb_array_elements(book->'holds') LOOP
        IF (h->>'until')::timestamp<=timezone('UTC',now()) THEN CONTINUE; END IF;
        SELECT r.*,z.public_id INTO bind FROM automation_resource_bindings r JOIN zigbee_coordinators z ON z.id=r.zigbee_coordinator_id
         WHERE z.public_id=(h->>'coordinator')::uuid AND z.user_id=owner_id AND z.archived_at IS NULL AND
          EXISTS (SELECT 1 FROM farm_execution_targets t WHERE t.farm_id=f AND t.topic_base=z.base_topic AND NOT t.local_only)
          AND r.zigbee_ieee_address=h->>'ieee' AND r.command_property=h->>'property' AND r.role=h->>'role' AND
          ((r.scope_type='ROOM' AND r.scope_id=f AND h->>'scope'='farm') OR (r.scope_type='BOX' AND EXISTS
            (SELECT 1 FROM automation_boxes b WHERE b.room_id=f AND b.id=r.scope_id AND b.farm_link_id::text=h->>'scope'))) LIMIT 1;
        IF NOT FOUND OR h->>'value' NOT IN (bind.on_value,bind.off_value) THEN CONTINUE; END IF;
        demand_target:=encode(sha256(convert_to(concat_ws(':',bind.public_id,bind.zigbee_ieee_address,bind.command_property),'UTF8')),'hex');
        IF merge_since IS NOT NULL AND EXISTS (SELECT 1 FROM automation_control_demands prior WHERE prior.user_id=owner_id
                AND prior.target_key=demand_target AND prior.source_type='manual' AND
                (prior.requested_at>=merge_since OR (prior.id=(h->>'id')::uuid AND prior.status='released'))) THEN CONTINUE; END IF;
        fingerprint:=encode(sha256(convert_to(concat_ws(':',bind.id,bind.scope_type,bind.scope_id,bind.role,demand_target,bind.on_value,bind.off_value),'UTF8')),'hex');
        INSERT INTO automation_control_demands(id,user_id,resource_id,target_key,binding_fingerprint,source_type,source_id,source_key,
            source_name,revision,priority,value_json,kind,status,requested_at,created_at,confirmed_at,expires_at,interrupted,duration_seconds)
         VALUES((h->>'id')::uuid,owner_id,bind.id,demand_target,fingerprint,'manual',(h->>'source')::uuid::text,'manual:'||(h->>'source')::uuid::text,
            'Ручное управление',(h->>'revision')::integer,(h->>'priority')::integer,(h->'value')::text,'manual','active',
            (h->>'requested')::timestamp,(h->>'requested')::timestamp,(h->>'confirmed')::timestamp,(h->>'until')::timestamp,false,(h->>'duration')::integer)
         ON CONFLICT (user_id,source_key) DO UPDATE SET status='active',expires_at=excluded.expires_at,binding_fingerprint=excluded.binding_fingerprint
            WHERE automation_control_demands.id=excluded.id AND automation_control_demands.target_key=excluded.target_key;
    END LOOP;
    RETURN true;
END;
$$;
