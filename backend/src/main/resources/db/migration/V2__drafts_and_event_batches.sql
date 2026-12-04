ALTER TABLE planning_jobs ADD COLUMN draft_revision integer NOT NULL DEFAULT 1;

CREATE TABLE driver_event_batches (
  tenant_id uuid NOT NULL, user_id uuid NOT NULL, idem_key text NOT NULL,
  request_hash text NOT NULL, result jsonb, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id,user_id,idem_key),
  FOREIGN KEY (tenant_id,user_id) REFERENCES memberships
);
