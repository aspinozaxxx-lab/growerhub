BEGIN;
INSERT INTO users (id,role,is_active,email) VALUES (710000,'user',true,'one@example.invalid'),(710001,'user',true,'two@example.invalid');
INSERT INTO automation_rooms(id,user_id,name,created_at,updated_at) VALUES (710000,710000,'test',now(),now()),(710001,710001,'other',now(),now());
INSERT INTO automation_boxes(id,room_id,name,created_at,updated_at,farm_link_id)
VALUES (712000,710000,'box',now(),now(),'e77e9aa1-97b8-4e56-8238-ff1044bb1111');
INSERT INTO devices(id,device_id,user_id) VALUES(710000,'GROVIKA_FE1201',710000),(710001,'GROVIKA_FE1202',710001);
INSERT INTO pumps(id,device_id,channel) VALUES(710000,710000,0),(710001,710001,0);
INSERT INTO farm_execution(farm_id,generation,mode,authority,revision)
VALUES(710000,'aa110000-0000-4000-b000-000000000001','reliability','local',3),(710001,'aa110000-0000-4000-b000-000000000002','reliability','local',3);
INSERT INTO farm_execution_targets(topic_base,farm_id) VALUES('gh/dev/GROVIKA_FE1201',710000),('gh/dev/GROVIKA_FE1202',710001);
INSERT INTO pump_watering_sessions(pump_id,device_id,device_key,active_device_key,channel,user_id,source,mode,phase,planned_duration_s,
 pulse_enabled,active_duration_s,journal_eligible,started_at,phase_started_at,last_command_at,updated_at,correlation_id,executor_key,execution_key)
VALUES(710000,710000,'GROVIKA_FE1201','GROVIKA_FE1201',0,710000,'automation','timed','running',17,false,0,true,
 timezone('UTC',now())-interval '4 seconds',timezone('UTC',now())-interval '4 seconds',timezone('UTC',now())-interval '4 seconds',now(),'first','native:710000','watering:712000:schedule:2026-01-03:09:00');
INSERT INTO pump_watering_session_boxes(session_id,box_id,room_id) SELECT id,712000,710000 FROM pump_watering_sessions WHERE correlation_id='first';
CREATE TEMP TABLE saved AS SELECT gh_standby_runtime(710000) AS book;
DELETE FROM pump_watering_sessions WHERE correlation_id='first';
UPDATE automation_boxes SET id=712100 WHERE id=712000;
DO $$
DECLARE book jsonb; cycle pump_watering_sessions%ROWTYPE;
BEGIN
 SELECT saved.book INTO book FROM saved;
 IF jsonb_array_length(book->'water')<>1 OR book->'water'->0->>'pending'<>'17' THEN RAISE EXCEPTION 'Missing bounded interval'; END IF;
 PERFORM gh_apply_standby(710000,book);
 PERFORM gh_apply_standby(710000,book);
 SELECT * INTO STRICT cycle FROM pump_watering_sessions WHERE pump_id=710000;
 IF cycle.phase<>'handover' OR cycle.handover_pending_s<>17 OR cycle.execution_key<>'watering:712100:schedule:2026-01-03:09:00'
 OR NOT EXISTS(SELECT 1 FROM pump_watering_session_boxes WHERE session_id=cycle.id AND box_id=712100) THEN RAISE EXCEPTION 'Invalid inherited cycle'; END IF;
 IF jsonb_array_length(gh_standby_runtime(710001)->'water')<>0 THEN RAISE EXCEPTION 'Wrong tenant'; END IF;
 BEGIN
   PERFORM gh_apply_standby(710001,book);
   RAISE EXCEPTION 'Foreign route was accepted';
 EXCEPTION WHEN raise_exception THEN IF SQLERRM<>'Watering route outside farm' THEN RAISE; END IF; END;
 UPDATE pump_watering_sessions SET phase='completed',active_device_key=NULL,finished_at=now(),active_duration_s=17 WHERE id=cycle.id;
 PERFORM gh_apply_standby(710000,book);
 IF EXISTS(SELECT 1 FROM pump_watering_sessions WHERE pump_id=710000 AND active_device_key IS NOT NULL) THEN RAISE EXCEPTION 'Completed cycle reopened'; END IF;
 INSERT INTO farm_water_intents(farm_id,generation,route,channel_key,start_at,payload)
 SELECT farm_id,generation,'gh/dev/GROVIKA_FE1201','0',timezone('UTC',now()),(book->'water'->0) || jsonb_build_object('start',timezone('UTC',now()),'key',null)
 FROM farm_execution WHERE farm_id=710000;
 IF jsonb_array_length(gh_standby_runtime(710000)->'water')<>2 THEN RAISE EXCEPTION 'Lost an uncommitted physical start'; END IF;
END $$;
ROLLBACK;
