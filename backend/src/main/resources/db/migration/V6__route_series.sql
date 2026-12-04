ALTER TABLE route_versions ADD COLUMN series_id uuid;
UPDATE route_versions SET series_id=md5(tenant_id::text || ':' || route_date::text || ':' || vehicle_id::text)::uuid;
ALTER TABLE route_versions ALTER COLUMN series_id SET NOT NULL;
CREATE INDEX route_series_versions ON route_versions(tenant_id,series_id,version DESC);
