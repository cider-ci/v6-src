-- exclusive_global_resources (legacy parity): at most one trial in
-- dispatching/executing per resource name, across tasks, jobs and executors
-- (deploy jobs lock their target host). The dispatcher compares the arrays.
ALTER TABLE tasks ADD COLUMN exclusive_global_resources text[] NOT NULL DEFAULT '{}';
CREATE INDEX tasks_exclusive_global_resources_idx ON tasks USING gin (exclusive_global_resources)
  WHERE exclusive_global_resources <> '{}';

-- backfill from the spec: map form {name: true} and list form [name]
UPDATE tasks SET exclusive_global_resources = sub.names
FROM (
  SELECT t.id,
         CASE jsonb_typeof(t.spec->'exclusive_global_resources')
           WHEN 'object' THEN (SELECT coalesce(array_agg(key), '{}') FROM jsonb_each(t.spec->'exclusive_global_resources') WHERE value = 'true'::jsonb)
           WHEN 'array'  THEN (SELECT coalesce(array_agg(elem), '{}') FROM jsonb_array_elements_text(t.spec->'exclusive_global_resources') elem)
           ELSE '{}'::text[]
         END AS names
  FROM tasks t
  -- (no `?` operator: the migration runner would take it for a parameter)
  WHERE t.spec->'exclusive_global_resources' IS NOT NULL
) sub
WHERE tasks.id = sub.id AND sub.names <> '{}';
