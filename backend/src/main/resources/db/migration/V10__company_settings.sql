ALTER TABLE tenants
  ADD COLUMN settings_version integer NOT NULL DEFAULT 1,
  ADD COLUMN planning_version integer NOT NULL DEFAULT 1,
  ADD COLUMN allow_optional_omissions boolean NOT NULL DEFAULT true,
  ADD COLUMN require_current_crm boolean NOT NULL DEFAULT false;
