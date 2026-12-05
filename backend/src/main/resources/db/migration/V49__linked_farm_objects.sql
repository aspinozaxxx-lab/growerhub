ALTER TABLE automation_boxes ADD COLUMN farm_link_id uuid UNIQUE;
ALTER TABLE plants ADD COLUMN farm_link_id uuid UNIQUE;
