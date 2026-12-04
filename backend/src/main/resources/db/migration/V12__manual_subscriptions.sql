CREATE TABLE subscriptions (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  id uuid NOT NULL,
  plan_name text NOT NULL CHECK (length(plan_name) BETWEEN 1 AND 100),
  invoice_reference text NOT NULL CHECK (length(invoice_reference) BETWEEN 1 AND 120),
  starts_on date NOT NULL,
  expires_on date NOT NULL CHECK (expires_on >= starts_on),
  monthly_deliveries integer NOT NULL CHECK (monthly_deliveries > 0),
  active_vehicles integer NOT NULL CHECK (active_vehicles > 0),
  recorded_at timestamptz NOT NULL DEFAULT now(),
  voided_at timestamptz,
  PRIMARY KEY (tenant_id,id)
);
CREATE INDEX subscriptions_period ON subscriptions(tenant_id,starts_on,expires_on) WHERE voided_at IS NULL;
CREATE UNIQUE INDEX subscriptions_invoice ON subscriptions(tenant_id,invoice_reference) WHERE voided_at IS NULL;
