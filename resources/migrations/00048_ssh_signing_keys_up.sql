-- SSH commit signatures (git -c gpg.format=ssh), next to GPG: trusted SSH
-- signing keys per user or global, and the kind of signature a commit
-- carries. The fingerprint of an SSH key is `SHA256:<base64>` and case
-- sensitive, a GPG fingerprint is hex; cider_ci_normalize_fingerprint
-- tells them apart wherever fingerprints are compared.

CREATE TABLE ssh_signing_keys (
  id uuid DEFAULT uuidv7() NOT NULL PRIMARY KEY,
  fingerprint text NOT NULL,
  key_type text NOT NULL,
  public_key text NOT NULL,
  name text NOT NULL,
  description text,
  user_id uuid REFERENCES users(id) ON DELETE CASCADE,
  source text CONSTRAINT ssh_signing_keys_source_check CHECK (source IN ('github')),
  created_at timestamp with time zone DEFAULT now() NOT NULL,
  updated_at timestamp with time zone DEFAULT now() NOT NULL,
  CONSTRAINT ssh_signing_keys_fingerprint_unique UNIQUE (fingerprint),
  CONSTRAINT ssh_signing_keys_fingerprint_format CHECK (fingerprint LIKE 'SHA256:%')
);

-- user_id IS NULL means globally trusted (admin-managed)
CREATE INDEX ssh_signing_keys_user_id_idx ON ssh_signing_keys USING btree (user_id);

ALTER TABLE commits ADD COLUMN signature_type text
  CONSTRAINT commits_signature_type_check CHECK (signature_type IN ('pgp', 'ssh'));
UPDATE commits SET signature_type = 'pgp' WHERE signature IS NOT NULL;
-- (the SSH-signed commits, so far stored as unsigned with the block inside
-- signed_message, are repaired by the Clojure part of this migration)

-- what the executor verifies SSH signatures with (reported on sync)
ALTER TABLE executors ADD COLUMN openssh_version text;

CREATE OR REPLACE FUNCTION cider_ci_normalize_fingerprint(p_fingerprint text)
RETURNS text AS $$
  SELECT CASE WHEN p_fingerprint LIKE 'SHA256:%' THEN p_fingerprint ELSE upper(p_fingerprint) END
$$ LANGUAGE sql IMMUTABLE;

-- as before (migration 34), with the SSH fingerprints kept case sensitive
CREATE OR REPLACE FUNCTION cider_ci_signature_accepted(p_fingerprint text, p_keys jsonb)
RETURNS boolean AS $$
  SELECT p_keys IS NULL
      OR jsonb_typeof(p_keys) <> 'array'
      OR jsonb_array_length(p_keys) = 0
      OR (p_fingerprint IS NOT NULL
          AND EXISTS (SELECT 1
                      FROM jsonb_array_elements(p_keys) AS k
                      WHERE jsonb_typeof(k->'fingerprints') = 'array'
                        AND k->'fingerprints' ? cider_ci_normalize_fingerprint(p_fingerprint)))
$$ LANGUAGE sql IMMUTABLE;
