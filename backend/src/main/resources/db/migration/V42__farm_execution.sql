CREATE TABLE farm_execution (
    farm_id INTEGER PRIMARY KEY REFERENCES automation_rooms(id) ON DELETE CASCADE,
    generation UUID NOT NULL, authority VARCHAR(16) NOT NULL,
    mode VARCHAR(16) NOT NULL, revision BIGINT NOT NULL,
    link_hash VARCHAR(64), last_contact TIMESTAMP WITH TIME ZONE,
    accepted_change UUID
);
CREATE TABLE farm_execution_targets (
    topic_base VARCHAR(255) PRIMARY KEY, farm_id INTEGER NOT NULL REFERENCES farm_execution(farm_id) ON DELETE CASCADE
);
CREATE INDEX farm_execution_target_farm ON farm_execution_targets(farm_id);
CREATE TABLE farm_execution_changes (
    id UUID PRIMARY KEY, farm_id INTEGER NOT NULL REFERENCES farm_execution(farm_id) ON DELETE CASCADE,
    generation UUID NOT NULL, mode VARCHAR(16) NOT NULL, base_revision BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL, requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    apply_after TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX farm_execution_changes_due ON farm_execution_changes(farm_id,status,apply_after);
