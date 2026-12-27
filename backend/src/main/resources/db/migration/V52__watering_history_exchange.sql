-- Podtverzhdenie svyazano s pokoleniem ustanovki, a ne s mestnym nomerom seansa.
ALTER TABLE pump_watering_sessions ADD COLUMN history_generation uuid;
ALTER TABLE pump_watering_sessions ADD COLUMN history_attempt_at timestamp;
CREATE INDEX ix_watering_exchange ON pump_watering_sessions(user_id, history_generation, id);
CREATE INDEX ix_watering_match ON pump_watering_sessions(executor_key, started_at);
CREATE INDEX ix_watering_native_start ON pump_watering_sessions(pump_id, started_at);
