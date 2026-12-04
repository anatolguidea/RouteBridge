CREATE TABLE reconciliation_reviews (
  tenant_id uuid NOT NULL, event_id uuid NOT NULL, actor_id uuid NOT NULL,
  disposition text NOT NULL CHECK (disposition IN ('DOCUMENTED','DUPLICATE','ESCALATED')),
  note text NOT NULL, reviewed_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(tenant_id,event_id), FOREIGN KEY (tenant_id,event_id) REFERENCES execution_events,
  FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships
);

CREATE TABLE tenant_limits (
  tenant_id uuid PRIMARY KEY REFERENCES tenants, plan_name text NOT NULL,
  monthly_deliveries integer CHECK (monthly_deliveries > 0),
  active_vehicles integer CHECK (active_vehicles > 0)
);
