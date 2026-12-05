import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import uuid


# Perechen kolonok ogranichivaet perenos dannyh odnoj fermoj.
TABLES = {
    "devices": ("id device_id name target_moisture watering_duration watering_timeout light_on_hour light_off_hour light_duration current_version firmware_hardware_profile execution_kind", "id IN (SELECT device_id FROM native_targets) AND user_id = :owner"),
    "sensors": ("id device_id type channel label detected created_at updated_at status status_changed_at last_error_at", "device_id IN (SELECT device_id FROM native_targets)"),
    "pumps": ("id device_id channel label created_at updated_at", "device_id IN (SELECT device_id FROM native_targets)"),
    "plants": ("id name planted_at plant_type strain growth_stage created_at updated_at harvested_at avatar_key avatar_stage", "id IN (SELECT plant_id FROM automation_box_plants WHERE box_id IN (SELECT id FROM boxes)) AND user_id = :owner"),
    "zigbee_coordinators": ("id public_id name mqtt_username base_topic status credential_issued_at created_at updated_at execution_kind transport_kind", "id IN (SELECT zigbee_coordinator_id FROM bindings) AND user_id = :owner AND transport_kind = 'ZIGBEE2MQTT' AND archived_at IS NULL"),
    "zigbee_device_snapshots": ("id coordinator_id ieee_address friendly_name device_type supported disabled coordinator bridge_device_json state_json last_state_at updated_at", "coordinator_id IN (SELECT id FROM coords)"),
    "zigbee_bridge_snapshots": ("id coordinator_id base_topic devices_json coordinator_ieee_address coordinator_json version updated_at", "coordinator_id IN (SELECT id FROM coords)"),
    "automation_rooms": ("id name enabled created_at updated_at weather_latitude weather_longitude weather_label", "id IN (SELECT id FROM room)"),
    "automation_boxes": ("id room_id name enabled created_at updated_at", "room_id IN (SELECT id FROM room)"),
    "automation_box_plants": ("id box_id plant_id created_at rate_ml_per_hour", "box_id IN (SELECT id FROM boxes)"),
    "automation_resource_bindings": ("id scope_type scope_id role source_type native_sensor_id native_pump_id zigbee_ieee_address zigbee_property command_property on_value off_value created_at updated_at zigbee_coordinator_id", "id IN (SELECT id FROM bindings)"),
    "automation_scenario_configs": ("id scope_type scope_id scenario_type enabled config_json created_at updated_at", "(scope_type='ROOM' AND scope_id IN (SELECT id FROM room)) OR (scope_type='BOX' AND scope_id IN (SELECT id FROM boxes)) OR (scope_type='RESOURCE' AND scope_id IN (SELECT id FROM bindings))"),
    "automation_rules": ("id revision enabled definition_json runtime_json created_at updated_at", "id IN (SELECT id FROM rules)"),
    "automation_rule_versions": ("id rule_id revision enabled definition_json created_at", "rule_id IN (SELECT id FROM rules)"),
}
OWNED = {"devices", "plants", "zigbee_coordinators", "automation_rooms", "automation_rules"}
SCOPE = TABLES["automation_scenario_configs"][1]
RUNTIME = {
    "pump_plant_bindings": ("id pump_id plant_id rate_ml_per_hour", "pump_id IN (SELECT native_pump_id FROM bindings) AND plant_id IN (SELECT plant_id FROM automation_box_plants WHERE box_id IN (SELECT id FROM boxes))"),
    "device_state_last": ("device_id state_json updated_at", "device_id IN (SELECT device_id FROM devices WHERE id IN (SELECT device_id FROM native_targets) AND user_id=:owner)"),
    "automation_scenario_states": ("id scope_type scope_id scenario_type status unavailable_reason last_evaluated_at last_action_at ac_request_active manual_pause_until runtime_json updated_at", SCOPE),
    "automation_rule_runs": ("id rule_id revision trigger_key definition_json binding_fingerprint status step_index next_at leased_until lease_key reason result_json created_at", "rule_id IN (SELECT id FROM rules) AND user_id=:owner"),
    "automation_control_demands": ("id resource_id target_key binding_fingerprint source_type source_id source_key source_name reason revision priority value_json kind status source_fingerprint requested_at created_at duration_seconds confirmed_at expires_at valid_until ack_deadline_at interrupted error", "resource_id IN (SELECT id FROM bindings) AND user_id=:owner"),
    "automation_control_channels": ("id resource_id target_key binding_fingerprint coordinator_id ieee_address property winner_id revision command_id value_json status requested_at dispatch_at ack_deadline_at confirmed_at error", "resource_id IN (SELECT id FROM bindings) AND user_id=:owner"),
    "pump_watering_sessions": ("id pump_id device_id device_key active_device_key channel pump_label source mode phase stopping_target_phase planned_duration_s max_active_duration_s pulse_enabled pulse_run_s pulse_pause_s active_duration_s journal_eligible started_at phase_started_at last_command_at finished_at updated_at correlation_id completion_reason error_message planned_water_volume_l ph fertilizers_per_liter executor_type zigbee_coordinator_id zigbee_ieee_address zigbee_property zigbee_on_value zigbee_off_value executor_key run_confirmed_at measured_water_volume_l water_meter_observed_at confirmed_pulse_count metered_pulse_count execution_key", "id IN (SELECT id FROM sessions)"),
    "pump_watering_session_boxes": ("id session_id box_id box_name room_id room_name", "session_id IN (SELECT id FROM sessions) AND (room_id IS NULL OR room_id IN (SELECT id FROM room))"),
    "pump_watering_session_plants": ("id session_id session_box_id plant_id plant_name rate_ml_per_hour duration_s water_volume_l", "session_id IN (SELECT id FROM sessions) AND owner_id=:owner AND session_box_id IN (SELECT id FROM pump_watering_session_boxes WHERE room_id IN (SELECT id FROM room))"),
    "pump_watering_session_leaks": ("id session_id session_box_id reference resource_binding_id source_type external_id property label available_at_start triggered_at_start", "session_id IN (SELECT id FROM sessions) AND session_box_id IN (SELECT id FROM pump_watering_session_boxes WHERE room_id IN (SELECT id FROM room))"),
}
RUNTIME_OWNED = {"automation_rule_runs", "automation_control_demands", "automation_control_channels", "pump_watering_sessions"}
CTE = """
WITH room AS (SELECT id FROM automation_rooms WHERE id=:farm AND user_id=:owner),
boxes AS (SELECT id FROM automation_boxes WHERE room_id IN (SELECT id FROM room)),
bindings AS (SELECT * FROM automation_resource_bindings WHERE (scope_type='ROOM' AND scope_id IN (SELECT id FROM room)) OR (scope_type='BOX' AND scope_id IN (SELECT id FROM boxes))),
native_targets AS (SELECT device_id FROM pumps WHERE id IN (SELECT native_pump_id FROM bindings)
                    UNION SELECT device_id FROM sensors WHERE id IN (SELECT native_sensor_id FROM bindings)),
coords AS (SELECT id FROM zigbee_coordinators WHERE id IN (SELECT zigbee_coordinator_id FROM bindings) AND user_id=:owner AND transport_kind='ZIGBEE2MQTT'),
sessions AS (SELECT id FROM pump_watering_sessions WHERE user_id=:owner AND (device_id IN (SELECT device_id FROM native_targets)
          OR zigbee_coordinator_id IN (SELECT id FROM coords))),
rules AS (SELECT id FROM automation_rules WHERE user_id=:owner AND (
  (definition_json::jsonb->>'scopeType'='ROOM' AND (definition_json::jsonb->>'scopeId')::integer IN (SELECT id FROM room)) OR
  (definition_json::jsonb->>'scopeType'='BOX' AND (definition_json::jsonb->>'scopeId')::integer IN (SELECT id FROM boxes))))
"""


def capture(owner, farm, destination, kind):
    if owner < 1 or farm < 1:
        raise ValueError("Нужны положительные идентификаторы владельца и фермы")
    tables = TABLES if kind == "observation" else TABLES | RUNTIME
    pairs = ["'version',1", "'farm',:farm", f"'kind','{kind}'",
             "'timezone',(SELECT timezone FROM users WHERE id=:owner AND EXISTS (SELECT 1 FROM room))"]
    for table,where in (("automation_boxes","room_id IN (SELECT id FROM room)"),
                        ("plants","user_id=:owner AND id IN (SELECT plant_id FROM automation_box_plants WHERE box_id IN (SELECT id FROM boxes))")):
        pairs.append(f"'{table}_links',(SELECT coalesce(jsonb_object_agg(id,to_jsonb(r)->>'farm_link_id'),'{{}}'::jsonb) FROM {table} r WHERE {where} AND to_jsonb(r)->>'farm_link_id' IS NOT NULL)")
    if kind == "handover":
        pairs.extend(["'generation',(SELECT generation FROM farm_execution WHERE farm_id=:farm AND authority='fenced')",
                      "'revision',(SELECT revision FROM farm_execution WHERE farm_id=:farm AND authority='fenced')",
                      "'routes',(SELECT jsonb_agg(topic_base ORDER BY topic_base) FROM farm_execution_targets WHERE farm_id=:farm)"])
    for table, (fields, predicate) in tables.items():
        query = f"SELECT {','.join(fields.split())} FROM {table} WHERE {predicate} ORDER BY {fields.split()[0]}"
        pairs.append(f"'{table}',(SELECT coalesce(jsonb_agg(to_jsonb(rows)),'[]'::jsonb) FROM ({query}) rows)")
    query = CTE + " SELECT jsonb_build_object(" + ",\n".join(pairs) + ");"
    result = subprocess.run(["psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-v", f"owner={owner}", "-v", f"farm={farm}", "-d", os.environ.get("PGDATABASE","growerhub")],
                            input="BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n" + query + "\nCOMMIT;", text=True,
                            encoding="utf-8", stdout=subprocess.PIPE, check=True, timeout=45)
    data = json.loads(result.stdout)
    if len(data["automation_rooms"]) != 1:
        raise ValueError("Ферма этого владельца не найдена")
    if kind == "handover" and (not data.get("generation") or not data.get("routes")):
        raise ValueError("Передача требует подключённого узла и остановленного облачного исполнителя")
    if kind != "observation" and (any(not r["finished_at"] for r in data["pump_watering_sessions"]) or
            any(r["status"] == "dispatching" for r in data["automation_rule_runs"]) or
            any(r["status"] in {"dispatching","awaiting"} for r in data["automation_control_channels"])):
        raise ValueError("Оборудование ещё выполняет команды. Дождитесь подтверждения")
    with os.fdopen(os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
        json.dump(data, out, ensure_ascii=False, separators=(",", ":"))
    print(kind, hashlib.sha256(destination.read_bytes()).hexdigest())


def restore(source, pairing=None):
    if source.stat().st_size > 128 * 1024 * 1024:
        raise ValueError("Снимок превышает допустимый размер")
    data = json.loads(source.read_text(encoding="utf-8"))
    kind = data.get("kind")
    if data.get("version") != 1 or kind not in {"observation","handover","rehearsal"} or len(data["automation_rooms"]) != 1:
        raise ValueError("Неподдерживаемый снимок")
    cwd = Path(__file__).resolve().parent
    def compose(*args, **kwargs):
        return subprocess.run(["docker", "compose", *args], cwd=cwd, check=True, timeout=60, **kwargs)
    shadow = compose("exec", "-T", "backend", "printenv", "DEPLOYMENT_LOCAL_OBSERVE_ONLY", capture_output=True, text=True).stdout.strip()
    if shadow.lower() != "true":
        raise ValueError("Импорт наблюдения разрешён только в проверочной установке")
    payload = base64.b64encode(json.dumps(data, ensure_ascii=False).encode("utf-8")).decode("ascii")
    sql = ["BEGIN;", "CREATE TEMP TABLE farm_import AS SELECT convert_from(decode('" + payload + "','base64'),'UTF8')::jsonb AS doc;",
           "LOCK TABLE users, automation_rooms IN SHARE ROW EXCLUSIVE MODE;",
           "DO $$ BEGIN IF (SELECT count(*) FROM users) <> 1 THEN RAISE EXCEPTION 'Expected one local owner'; END IF; END $$;",
           "UPDATE users SET timezone=(SELECT doc->>'timezone' FROM farm_import), onboarding_completed_at=now();"]
    if kind == "handover":
        generation = uuid.UUID(data["generation"])
        farm = int(data["farm"])
        sql.append(f"""DO $$ BEGIN IF (SELECT count(*) FROM automation_rooms) <> 1 OR NOT EXISTS
            (SELECT 1 FROM farm_execution WHERE farm_id={farm} AND authority='unassigned' AND node_token IS NOT NULL
              AND generation='{generation}' FOR UPDATE) THEN RAISE EXCEPTION 'Expected paired observation farm'; END IF; END $$;""")
    else:
        sql.append("DO $$ BEGIN IF EXISTS (SELECT 1 FROM automation_rooms) THEN RAISE EXCEPTION 'Expected an empty local farm'; END IF; END $$;")
    tables = TABLES if kind == "observation" else TABLES | RUNTIME
    for table, (fields, _) in tables.items():
        columns = fields.split()
        if not isinstance(data.get(table), list) or any(set(row) != set(columns) for row in data[table]):
            raise ValueError(f"Некорректные поля {table}")
        select = ["'OFFLINE'" if table == "zigbee_coordinators" and c == "status" else "r." + c for c in columns]
        if table in OWNED | RUNTIME_OWNED or table == "pump_watering_session_plants":
            columns.append("owner_id" if table == "pump_watering_session_plants" else "user_id")
            select.append("(SELECT id FROM users)")
        key = columns[0]
        on_conflict = ""
        if kind == "handover":
            if table in TABLES and table not in {"zigbee_device_snapshots","zigbee_bridge_snapshots"}:
                sql.append(f"""DO $$ BEGIN IF EXISTS (SELECT 1 FROM {table} existing WHERE NOT EXISTS
                    (SELECT 1 FROM farm_import, jsonb_array_elements(doc->'{table}') item WHERE item->>'{key}'=existing.{key}::text))
                    THEN RAISE EXCEPTION 'Observation roster changed: {table}'; END IF; END $$;""")
            update = ",".join(f"{c}=excluded.{c}" for c in columns if c != key)
            on_conflict = f" ON CONFLICT ({key}) DO UPDATE SET {update}"
        sql.append(f"INSERT INTO {table} ({','.join(columns)}) SELECT {','.join(select)} FROM farm_import CROSS JOIN LATERAL jsonb_populate_recordset(NULL::{table},doc->'{table}') r {on_conflict};")
        if key == "id" and table not in ("automation_rules", "automation_rule_versions","automation_rule_runs","automation_control_demands","automation_control_channels","zigbee_bridge_snapshots"):
            sql.append(f"SELECT setval(s,coalesce((SELECT max(id) FROM {table}),1),EXISTS(SELECT 1 FROM {table})) FROM (SELECT pg_get_serial_sequence('{table}','id') s) seq WHERE s IS NOT NULL;")
    if kind == "handover":
        checksum = hashlib.sha256(source.read_bytes()).hexdigest()
        sql.extend([f"UPDATE farm_execution SET revision={int(data['revision'])},checkpoint='{checksum}' WHERE farm_id={farm};",
                    f"INSERT INTO farm_execution_targets(topic_base,farm_id) SELECT jsonb_array_elements_text(doc->'routes'),{farm} FROM farm_import ON CONFLICT DO NOTHING;"])
    if pairing is not None:
        import re
        farm=int(data["farm"])
        generation=uuid.UUID(pairing["generation"])
        token=pairing["token"]
        if kind!="observation" or farm!=pairing["farmId"] or re.fullmatch(r"[A-Za-z0-9_-]{43}",token) is None:
            raise ValueError("Неверная привязка фермы")
        hashed=hashlib.sha256(token.encode("ascii")).hexdigest()
        sql.append(f"INSERT INTO farm_execution(farm_id,generation,authority,mode,revision,link_hash,node_token,report_due) VALUES({farm},'{generation}','unassigned','observation',0,'{hashed}','{token}',false);")
    for table in ("automation_boxes","plants"):
        links = data.get(table + "_links", {})
        allowed = {row["id"] for row in data[table]}
        for key, value in links.items():
            row_id = int(key)
            if row_id not in allowed:
                raise ValueError("Ключ объекта находится вне фермы")
            link = uuid.UUID(value)
            sql.append(f"UPDATE {table} SET farm_link_id='{link}' WHERE id={row_id};")
    sql.append("COMMIT;")
    settings=dict(line.split("=",1) for line in (cwd/".env").read_text().splitlines() if "=" in line)
    database=settings.get("LOCAL_DATABASE_NAME","growerhub")
    compose("exec", "-T", "db", "psql", "-Xq", "-U", "growerhub", "-d", database, "-v", "ON_ERROR_STOP=1",
            input="\n".join(sql), text=True, encoding="utf-8", stdout=subprocess.DEVNULL)
    print("Загружены конфигурация и сохранённые показания. Исполнение выключено.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="action", required=True)
    get = sub.add_parser("capture")
    get.add_argument("--owner", required=True, type=int)
    get.add_argument("--farm", required=True, type=int)
    get.add_argument("--kind", choices=["observation", "rehearsal", "handover"], default="observation")
    get.add_argument("file", type=Path)
    put = sub.add_parser("restore")
    put.add_argument("file", type=Path)
    args = parser.parse_args()
    if args.action == "capture":
        capture(args.owner, args.farm, args.file, args.kind)
    else:
        restore(args.file)
