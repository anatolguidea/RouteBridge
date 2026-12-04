ALTER TABLE memberships ADD COLUMN version integer NOT NULL DEFAULT 1;
ALTER TABLE memberships ADD COLUMN access_changed_at timestamptz;

CREATE TABLE membership_invitations (
  tenant_id uuid NOT NULL REFERENCES tenants,
  id uuid NOT NULL,
  email text NOT NULL,
  role text NOT NULL CHECK (role IN ('ADMIN','DISPATCHER','DRIVER','FINANCE')),
  token_hash text NOT NULL UNIQUE,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL,
  revoked_at timestamptz,
  accepted_at timestamptz,
  accepted_by uuid,
  PRIMARY KEY (tenant_id,id),
  FOREIGN KEY (tenant_id,created_by) REFERENCES memberships,
  FOREIGN KEY (tenant_id,accepted_by) REFERENCES memberships,
  CHECK ((accepted_at IS NULL) = (accepted_by IS NULL)),
  CHECK (accepted_at IS NULL OR revoked_at IS NULL)
);
CREATE UNIQUE INDEX membership_invitations_pending ON membership_invitations (tenant_id,email)
  WHERE revoked_at IS NULL AND accepted_at IS NULL;
CREATE INDEX membership_invitations_recent ON membership_invitations (tenant_id,created_at DESC);
