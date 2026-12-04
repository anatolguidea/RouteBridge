CREATE TABLE route_measurements (
  tenant_id uuid NOT NULL, route_id uuid NOT NULL, version integer NOT NULL DEFAULT 1, actor_id uuid NOT NULL,
  distance_meters bigint NOT NULL CHECK (distance_meters >= 0),
  duration_seconds bigint NOT NULL CHECK (duration_seconds >= 0),
  cost_minor bigint CHECK (cost_minor >= 0), source text NOT NULL CHECK (source IN ('ODOMETER','TELEMATICS','MANUAL_LOG')),
  reference text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(tenant_id,route_id), FOREIGN KEY (tenant_id,route_id) REFERENCES route_versions,
  FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);
