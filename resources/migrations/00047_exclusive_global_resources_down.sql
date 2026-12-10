DROP INDEX IF EXISTS tasks_exclusive_global_resources_idx;
ALTER TABLE tasks DROP COLUMN IF EXISTS exclusive_global_resources;
