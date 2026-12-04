-- API tokens (legacy parity): a user's secret for scripts and agents, with
-- scopes. read/write apply to what the user may do, admin_read/admin_write
-- additionally to the admin routes (only for admins). Only the hash is
-- stored; token_part is the prefix shown in listings.
CREATE TABLE api_tokens (
  id                uuid PRIMARY KEY DEFAULT uuidv7(),
  user_id           uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
  token_hash        text NOT NULL UNIQUE,
  token_part        text NOT NULL,
  description       text,
  revoked           boolean NOT NULL DEFAULT false,
  scope_read        boolean NOT NULL DEFAULT true,
  scope_write       boolean NOT NULL DEFAULT false,
  scope_admin_read  boolean NOT NULL DEFAULT false,
  scope_admin_write boolean NOT NULL DEFAULT false,
  expires_at        timestamptz NOT NULL DEFAULT (now() + interval '1 year'),
  last_used_at      timestamptz,
  created_at        timestamptz NOT NULL DEFAULT now(),
  updated_at        timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT sensible_scope_write       CHECK (NOT scope_write OR scope_read),
  CONSTRAINT sensible_scope_admin_read  CHECK (NOT scope_admin_read OR scope_read),
  CONSTRAINT sensible_scope_admin_write CHECK (NOT scope_admin_write OR (scope_admin_read AND scope_write))
);
CREATE INDEX api_tokens_user_id_idx ON api_tokens (user_id);
