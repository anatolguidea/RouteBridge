ALTER TABLE route_stops ADD COLUMN address_snapshot text;
UPDATE route_stops s SET address_snapshot=a.raw_text FROM deliveries d
  JOIN addresses a ON (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
  WHERE (s.tenant_id,s.delivery_id)=(d.tenant_id,d.id);
ALTER TABLE route_stops ALTER COLUMN address_snapshot SET NOT NULL;

CREATE TABLE geocoding_cache (
  tenant_id uuid NOT NULL REFERENCES tenants, id text NOT NULL, candidates jsonb NOT NULL,
  expires_at timestamptz NOT NULL, PRIMARY KEY(tenant_id,id)
);
