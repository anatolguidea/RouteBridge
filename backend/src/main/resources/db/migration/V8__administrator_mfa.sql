CREATE TABLE account_mfa (
  user_id uuid PRIMARY KEY REFERENCES users,
  factor_id uuid NOT NULL,
  secret_cipher text,
  last_step bigint CHECK (last_step >= 0),
  ticket_hash text,
  ticket_expires_at timestamptz,
  failures integer NOT NULL DEFAULT 0 CHECK (failures BETWEEN 0 AND 5),
  failures_expire_at timestamptz,
  CHECK (
    (secret_cipher IS NULL AND last_step IS NULL AND ticket_hash IS NOT NULL AND ticket_expires_at IS NOT NULL)
    OR (secret_cipher IS NOT NULL AND last_step IS NOT NULL AND ticket_hash IS NULL AND ticket_expires_at IS NULL)
  )
);
