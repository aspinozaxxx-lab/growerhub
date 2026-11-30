ALTER TABLE farm_execution ADD COLUMN home_origin VARCHAR(128);
ALTER TABLE farm_execution_targets ADD COLUMN inventory_hash VARCHAR(64);
