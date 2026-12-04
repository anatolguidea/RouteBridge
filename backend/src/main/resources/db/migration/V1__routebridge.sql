CREATE EXTENSION IF NOT EXISTS postgis;

CREATE TABLE tenants (
  id uuid PRIMARY KEY, name text NOT NULL, timezone text NOT NULL DEFAULT 'Europe/Chisinau',
  language text NOT NULL DEFAULT 'ro' CHECK (language IN ('ro','ru')), demo boolean NOT NULL DEFAULT false
);
CREATE TABLE users (
  id uuid PRIMARY KEY, email text UNIQUE NOT NULL, name text NOT NULL, password_hash text NOT NULL,
  active boolean NOT NULL DEFAULT true
);
CREATE TABLE memberships (
  tenant_id uuid REFERENCES tenants, user_id uuid REFERENCES users,
  role text NOT NULL CHECK (role IN ('OWNER','ADMIN','DISPATCHER','DRIVER','FINANCE')),
  active boolean NOT NULL DEFAULT true, PRIMARY KEY (tenant_id,user_id)
);
CREATE TABLE connections (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL,
  provider text NOT NULL CHECK (provider IN ('FILE','API','BITRIX24','AMOCRM')),
  external_account_id text NOT NULL, name text NOT NULL, domain text, credential text,
  key_hash text UNIQUE, callback_hash text UNIQUE, status text NOT NULL DEFAULT 'CONNECTED',
  last_success_at timestamptz, last_attempt_at timestamptz, checked_at timestamptz,
  config jsonb NOT NULL DEFAULT '{}',
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,provider,external_account_id)
);
CREATE TABLE mapping_versions (
  tenant_id uuid NOT NULL, connection_id uuid NOT NULL, version int NOT NULL,
  rules jsonb NOT NULL, schema_hash text, actor_id uuid, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id,connection_id,version),
  FOREIGN KEY (tenant_id,connection_id) REFERENCES connections,
  FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);
CREATE TABLE source_records (
  tenant_id uuid NOT NULL, id uuid NOT NULL, connection_id uuid NOT NULL,
  entity_type text NOT NULL, external_id text NOT NULL, delivery_key text NOT NULL,
  source_revision bigint NOT NULL, source_updated_at timestamptz NOT NULL,
  payload_hash text NOT NULL, classification text NOT NULL, mapping_version int,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,connection_id,entity_type,external_id,delivery_key),
  FOREIGN KEY (tenant_id,connection_id) REFERENCES connections,
  FOREIGN KEY (tenant_id,connection_id,mapping_version) REFERENCES mapping_versions
);
CREATE TABLE orders (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL, connection_id uuid NOT NULL,
  entity_type text NOT NULL, external_id text NOT NULL,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,connection_id,entity_type,external_id),
  FOREIGN KEY (tenant_id,connection_id) REFERENCES connections
);
CREATE TABLE order_source_refs (
  tenant_id uuid NOT NULL, order_id uuid NOT NULL, source_record_id uuid NOT NULL,
  PRIMARY KEY (tenant_id,source_record_id),
  FOREIGN KEY (tenant_id,order_id) REFERENCES orders,
  FOREIGN KEY (tenant_id,source_record_id) REFERENCES source_records
);
CREATE TABLE addresses (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL, raw_text text NOT NULL,
  components jsonb NOT NULL, point geometry(Point,4326), state text NOT NULL DEFAULT 'unresolved',
  confirmed_by uuid, confirmed_at timestamptz, prior_point geometry(Point,4326),
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,confirmed_by) REFERENCES memberships,
  CHECK (state IN ('confirmed_pin','building_match','street_only','locality_only','ambiguous','out_of_service_area','unresolved'))
);
CREATE TABLE deliveries (
  tenant_id uuid NOT NULL, id uuid NOT NULL, order_id uuid NOT NULL, source_record_id uuid NOT NULL,
  delivery_key text NOT NULL, address_id uuid NOT NULL, delivery_date date NOT NULL,
  version int NOT NULL DEFAULT 1, eligibility_state text NOT NULL,
  execution_state text NOT NULL DEFAULT 'pending', window_start time NOT NULL, window_end time NOT NULL,
  window_rule text NOT NULL CHECK (window_rule IN ('service_start','service_end')),
  service_seconds int NOT NULL CHECK (service_seconds BETWEEN 0 AND 14400),
  weight_grams bigint CHECK (weight_grams >= 0), volume_cm3 bigint CHECK (volume_cm3 >= 0),
  cod_minor bigint CHECK (cod_minor >= 0), currency char(3), contact_name text, phone text, instructions text,
  issues jsonb NOT NULL DEFAULT '[]', required boolean NOT NULL DEFAULT true,
  tags jsonb NOT NULL DEFAULT '[]', exception text,
  source_status text, updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,order_id,delivery_key), UNIQUE (tenant_id,source_record_id),
  FOREIGN KEY (tenant_id,order_id) REFERENCES orders,
  FOREIGN KEY (tenant_id,source_record_id) REFERENCES source_records,
  FOREIGN KEY (tenant_id,address_id) REFERENCES addresses,
  CHECK (eligibility_state IN ('ready','blocked','excluded','cancelled')),
  CHECK (execution_state IN ('pending','in_progress','delivered','failed','rescheduled')),
  CHECK ((cod_minor IS NULL) = (currency IS NULL)), CHECK (window_start < window_end)
);
CREATE INDEX deliveries_daily ON deliveries (tenant_id, delivery_date, eligibility_state, id);

CREATE TABLE depots (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL, name text NOT NULL, address text NOT NULL,
  point geometry(Point,4326) NOT NULL, loading_seconds int NOT NULL CHECK (loading_seconds >= 0),
  active boolean NOT NULL DEFAULT true, version int NOT NULL DEFAULT 1,
  PRIMARY KEY (tenant_id,id)
);
CREATE TABLE drivers (
  tenant_id uuid NOT NULL, id uuid NOT NULL, user_id uuid NOT NULL, name text NOT NULL,
  active boolean NOT NULL DEFAULT true, tags jsonb NOT NULL DEFAULT '[]', version int NOT NULL DEFAULT 1,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,user_id), FOREIGN KEY (tenant_id,user_id) REFERENCES memberships
);
CREATE TABLE vehicles (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL, name text NOT NULL, plate text NOT NULL,
  capacity_grams bigint NOT NULL CHECK (capacity_grams > 0), capacity_cm3 bigint CHECK (capacity_cm3 > 0),
  fixed_cost_minor int NOT NULL CHECK (fixed_cost_minor >= 0),
  cost_per_km_minor int NOT NULL CHECK (cost_per_km_minor >= 0),
  cost_per_min_minor int NOT NULL CHECK (cost_per_min_minor >= 0),
  tags jsonb NOT NULL DEFAULT '[]', active boolean NOT NULL DEFAULT true,
  version int NOT NULL DEFAULT 1, PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,plate)
);
CREATE TABLE shifts (
  tenant_id uuid NOT NULL, id uuid NOT NULL, shift_date date NOT NULL,
  vehicle_id uuid NOT NULL, driver_id uuid NOT NULL, start_time time NOT NULL, end_time time NOT NULL,
  break_start time, break_seconds int NOT NULL DEFAULT 0 CHECK (break_seconds BETWEEN 0 AND 14400),
  active boolean NOT NULL DEFAULT true, version int NOT NULL DEFAULT 1,
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,vehicle_id) REFERENCES vehicles,
  FOREIGN KEY (tenant_id,driver_id) REFERENCES drivers, CHECK (start_time < end_time),
  CHECK ((break_start IS NULL) = (break_seconds = 0))
);
CREATE UNIQUE INDEX shift_driver_day ON shifts (tenant_id,shift_date,driver_id) WHERE active;
CREATE UNIQUE INDEX shift_vehicle_day ON shifts (tenant_id,shift_date,vehicle_id) WHERE active;

CREATE TABLE jobs (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL,
  kind text NOT NULL CHECK (kind IN ('IMPORT','PLAN','CRM_SYNC','CRM_WRITE')),
  dedupe_key text NOT NULL, request_hash text NOT NULL,
  state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','RUNNING','DONE','FAILED','CANCELLED','STALE')),
  attempts int NOT NULL DEFAULT 0, claim_generation bigint NOT NULL DEFAULT 0,
  available_at timestamptz NOT NULL DEFAULT now(), lease_until timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  payload jsonb NOT NULL, result jsonb, error_code text,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,kind,dedupe_key)
);
CREATE INDEX jobs_available ON jobs (kind,state,available_at,lease_until);
CREATE TABLE planning_jobs (
  tenant_id uuid NOT NULL, id uuid NOT NULL, plan_date date NOT NULL, depot_id uuid NOT NULL,
  input_hash text NOT NULL, snapshot jsonb NOT NULL, matrix jsonb, solution jsonb,
  published_at timestamptz, publication_key text, publication_hash text,
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,id) REFERENCES jobs,
  FOREIGN KEY (tenant_id,depot_id) REFERENCES depots
);
CREATE TABLE route_versions (
  tenant_id uuid NOT NULL, id uuid NOT NULL, plan_id uuid NOT NULL, shift_id uuid NOT NULL,
  route_date date NOT NULL, vehicle_id uuid NOT NULL, driver_id uuid NOT NULL,
  version int NOT NULL DEFAULT 1, state text NOT NULL DEFAULT 'published',
  published_at timestamptz NOT NULL DEFAULT now(), downloaded_at timestamptz, accepted_at timestamptz,
  loaded_at timestamptz, completed_at timestamptz, geometry jsonb, estimate jsonb NOT NULL,
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,plan_id) REFERENCES planning_jobs,
  FOREIGN KEY (tenant_id,shift_id) REFERENCES shifts, FOREIGN KEY (tenant_id,vehicle_id) REFERENCES vehicles,
  FOREIGN KEY (tenant_id,driver_id) REFERENCES drivers,
  CHECK (state IN ('published','revision_required','completed','withdrawn'))
);
CREATE UNIQUE INDEX route_driver_day ON route_versions (tenant_id,route_date,driver_id) WHERE state <> 'withdrawn';
CREATE UNIQUE INDEX route_vehicle_day ON route_versions (tenant_id,route_date,vehicle_id) WHERE state <> 'withdrawn';
CREATE TABLE route_stops (
  tenant_id uuid NOT NULL, id uuid NOT NULL, route_id uuid NOT NULL, delivery_id uuid NOT NULL,
  position int NOT NULL, active boolean NOT NULL DEFAULT true, eta timestamptz NOT NULL,
  service_end timestamptz NOT NULL, remaining_grams bigint NOT NULL, point geometry(Point,4326) NOT NULL,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,route_id,position), UNIQUE (tenant_id,id,delivery_id),
  FOREIGN KEY (tenant_id,route_id) REFERENCES route_versions, FOREIGN KEY (tenant_id,delivery_id) REFERENCES deliveries
);
CREATE UNIQUE INDEX delivery_allocation ON route_stops (tenant_id,delivery_id) WHERE active;
CREATE TABLE route_exceptions (
  tenant_id uuid NOT NULL, id uuid NOT NULL, stop_id uuid NOT NULL,
  reason text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), resolved_at timestamptz,
  resolution text, PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,stop_id) REFERENCES route_stops
);
CREATE UNIQUE INDEX route_open_exception ON route_exceptions(tenant_id,stop_id,reason) WHERE resolved_at IS NULL;
CREATE TABLE execution_events (
  tenant_id uuid NOT NULL, event_id uuid NOT NULL, device_id uuid NOT NULL, user_id uuid NOT NULL,
  route_id uuid NOT NULL, payload jsonb NOT NULL, payload_hash text NOT NULL, result text NOT NULL, reason text,
  received_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (tenant_id,event_id),
  FOREIGN KEY (tenant_id,user_id) REFERENCES memberships, FOREIGN KEY (tenant_id,route_id) REFERENCES route_versions
);
CREATE TABLE delivery_attempts (
  tenant_id uuid NOT NULL, id uuid NOT NULL, delivery_id uuid NOT NULL, stop_id uuid NOT NULL,
  event_id uuid NOT NULL, occurred_at timestamptz NOT NULL, outcome text NOT NULL, reason text,
  PRIMARY KEY (tenant_id,id), UNIQUE (tenant_id,event_id), UNIQUE (tenant_id,stop_id),
  FOREIGN KEY (tenant_id,stop_id,delivery_id) REFERENCES route_stops (tenant_id,id,delivery_id),
  FOREIGN KEY (tenant_id,event_id) REFERENCES execution_events
);
CREATE TABLE cash_transactions (
  tenant_id uuid NOT NULL, id uuid NOT NULL, delivery_id uuid NOT NULL, attempt_id uuid,
  parent_id uuid, actor_id uuid NOT NULL, amount_minor bigint NOT NULL, currency char(3) NOT NULL,
  type text NOT NULL CHECK (type IN ('COLLECTED','HANDED_OVER','CORRECTION')), reason text,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (tenant_id,id),
  FOREIGN KEY (tenant_id,delivery_id) REFERENCES deliveries, FOREIGN KEY (tenant_id,attempt_id) REFERENCES delivery_attempts,
  FOREIGN KEY (tenant_id,parent_id) REFERENCES cash_transactions, FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);
CREATE UNIQUE INDEX cash_collected ON cash_transactions (tenant_id,attempt_id) WHERE type='COLLECTED';

CREATE TABLE sync_runs (
  tenant_id uuid NOT NULL, job_id uuid NOT NULL, connection_id uuid NOT NULL,
  mapping_version int NOT NULL, checkpoint jsonb NOT NULL DEFAULT '{}', state text NOT NULL DEFAULT 'RUNNING',
  started_at timestamptz NOT NULL DEFAULT now(), completed_at timestamptz,
  PRIMARY KEY (tenant_id,job_id), FOREIGN KEY (tenant_id,job_id) REFERENCES jobs,
  FOREIGN KEY (tenant_id,connection_id,mapping_version) REFERENCES mapping_versions
);
CREATE TABLE sync_items (
  tenant_id uuid NOT NULL, job_id uuid NOT NULL, external_id text NOT NULL, result jsonb NOT NULL,
  PRIMARY KEY (tenant_id,job_id,external_id), FOREIGN KEY (tenant_id,job_id) REFERENCES sync_runs
);
CREATE TABLE inbox (
  tenant_id uuid NOT NULL, connection_id uuid NOT NULL, dedupe_key text NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (tenant_id,connection_id,dedupe_key),
  FOREIGN KEY (tenant_id,connection_id) REFERENCES connections
);
CREATE TABLE outbox (
  tenant_id uuid NOT NULL, id uuid NOT NULL, connection_id uuid NOT NULL, delivery_id uuid NOT NULL,
  desired_version int NOT NULL, payload jsonb NOT NULL, state text NOT NULL DEFAULT 'PENDING',
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (tenant_id,id),
  UNIQUE(tenant_id,connection_id,delivery_id,desired_version),
  FOREIGN KEY (tenant_id,connection_id) REFERENCES connections, FOREIGN KEY (tenant_id,delivery_id) REFERENCES deliveries
);
CREATE TABLE audit_log (
  tenant_id uuid NOT NULL REFERENCES tenants, id uuid NOT NULL, actor_id uuid,
  action text NOT NULL, target_id uuid, details jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);
CREATE INDEX audit_recent ON audit_log(tenant_id,created_at DESC);

CREATE TABLE road_matrices (
  tenant_id uuid NOT NULL REFERENCES tenants, id text NOT NULL,
  profile text NOT NULL, map_version text NOT NULL, value jsonb NOT NULL,
  expires_at timestamptz NOT NULL, PRIMARY KEY (tenant_id,id)
);
CREATE TABLE proof_intents (
  tenant_id uuid NOT NULL, id uuid NOT NULL, attempt_id uuid NOT NULL, actor_id uuid NOT NULL,
  media_type text NOT NULL, size_bytes integer NOT NULL, sha256 text, expires_at timestamptz NOT NULL,
  PRIMARY KEY (tenant_id,id), FOREIGN KEY (tenant_id,attempt_id) REFERENCES delivery_attempts,
  FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);
