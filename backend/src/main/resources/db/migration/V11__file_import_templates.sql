CREATE TABLE file_import_templates (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  id uuid NOT NULL,
  name text NOT NULL,
  format text NOT NULL,
  delimiter text,
  sheet_name text,
  mapping jsonb NOT NULL,
  PRIMARY KEY (tenant_id,id),
  CHECK ((format='csv' AND delimiter IS NOT NULL AND delimiter IN (',',';','tab') AND sheet_name IS NULL)
      OR (format='xlsx' AND delimiter IS NULL AND sheet_name IS NOT NULL))
);
CREATE UNIQUE INDEX file_import_templates_name ON file_import_templates(tenant_id,lower(name));
