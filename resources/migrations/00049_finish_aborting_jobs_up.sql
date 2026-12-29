-- Jobs aborted while none of their trials was running stayed in aborting
-- for good: no executor report came to end them (fixed in jobs.abort).
UPDATE jobs
SET state = 'aborted', finished_at = COALESCE(finished_at, updated_at)
WHERE state = 'aborting'
  AND NOT EXISTS (SELECT 1 FROM tasks
                  WHERE tasks.job_id = jobs.id
                    AND tasks.state NOT IN ('passed', 'failed', 'defective', 'aborted'));
