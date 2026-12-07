-- The old check `id ~ '[a-z]+[a-z_-]+'` was not anchored: any id containing
-- two lowercase letters passed, e.g. 'Madek Exporter' (ZHdK 2026-12-03),
-- whose space then broke the git proxy URL on the executors. Anchored, with
-- digits (cider-ci-v6). NOT VALID: existing rows are left alone, new and
-- changed ones are checked.
ALTER TABLE repositories DROP CONSTRAINT IF EXISTS id_is_simple;
ALTER TABLE repositories ADD CONSTRAINT id_is_simple CHECK (id ~ '^[a-z][a-z0-9_-]*$') NOT VALID;
