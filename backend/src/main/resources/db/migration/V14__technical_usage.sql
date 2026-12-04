CREATE TABLE technical_usage (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  resource text NOT NULL CHECK (resource IN ('IMPORT_ROWS','FILE_PREVIEWS','GEOCODER_REQUESTS','PLANNING_REQUESTS')),
  window_start timestamptz NOT NULL,
  used bigint NOT NULL CHECK (used >= 0),
  PRIMARY KEY (tenant_id,resource)
);
