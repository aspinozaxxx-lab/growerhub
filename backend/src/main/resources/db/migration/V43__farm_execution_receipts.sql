ALTER TABLE farm_execution ADD COLUMN node_token VARCHAR(64);
ALTER TABLE farm_execution ADD COLUMN report_due BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE farm_execution ADD COLUMN checkpoint VARCHAR(64);
