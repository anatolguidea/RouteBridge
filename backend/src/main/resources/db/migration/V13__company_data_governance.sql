ALTER TABLE tenants
  ADD COLUMN import_retention_days integer CHECK (import_retention_days BETWEEN 7 AND 365),
  ADD COLUMN import_retention_version integer NOT NULL DEFAULT 1;

ALTER TABLE jobs ADD COLUMN payload_purged_at timestamptz;
CREATE INDEX jobs_import_retention ON jobs(tenant_id,updated_at,id)
  WHERE kind='IMPORT' AND state='FAILED' AND payload_purged_at IS NULL;
