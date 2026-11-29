ALTER TABLE farm_execution ADD COLUMN pairing_code_hash VARCHAR(64);
ALTER TABLE farm_execution ADD COLUMN pairing_code_until TIMESTAMP WITH TIME ZONE;
