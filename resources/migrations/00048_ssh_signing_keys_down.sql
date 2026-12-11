CREATE OR REPLACE FUNCTION cider_ci_signature_accepted(p_fingerprint text, p_keys jsonb)
RETURNS boolean AS $$
  SELECT p_keys IS NULL
      OR jsonb_typeof(p_keys) <> 'array'
      OR jsonb_array_length(p_keys) = 0
      OR (p_fingerprint IS NOT NULL
          AND EXISTS (SELECT 1
                      FROM jsonb_array_elements(p_keys) AS k
                      WHERE jsonb_typeof(k->'fingerprints') = 'array'
                        AND k->'fingerprints' ? upper(p_fingerprint)))
$$ LANGUAGE sql IMMUTABLE;
DROP FUNCTION IF EXISTS cider_ci_normalize_fingerprint(text);
ALTER TABLE executors DROP COLUMN IF EXISTS openssh_version;
UPDATE commits SET signature_fingerprint = NULL WHERE signature_type = 'ssh';
ALTER TABLE commits DROP COLUMN IF EXISTS signature_type;
DROP TABLE IF EXISTS ssh_signing_keys;
