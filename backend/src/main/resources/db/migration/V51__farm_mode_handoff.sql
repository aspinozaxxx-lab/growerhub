ALTER TABLE farm_execution
    ADD COLUMN home_switch_capable boolean NOT NULL DEFAULT false,
    ADD COLUMN handoff_id uuid,
    ADD COLUMN handoff_at timestamptz,
    ADD COLUMN handoff_route varchar(8);

ALTER TABLE farm_execution_changes ADD COLUMN keep_link boolean;
ALTER TABLE device_state_last ADD COLUMN direct_broker_handoff boolean, ADD COLUMN direct_broker_mode varchar(16);
