-- Tolko dlya vklyuchenij nasosa bez seansa teplitsy.
ALTER TABLE plant_journal_watering_details ADD COLUMN history_generation uuid;
CREATE INDEX ix_direct_pump_history ON plant_journal_watering_details(plant_id, history_generation, id)
    WHERE pump_session_id IS NULL AND mode IS NULL;
