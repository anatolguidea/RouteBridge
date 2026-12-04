CREATE TABLE reconciliation_applications (
    tenant_id uuid NOT NULL,
    event_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    note text NOT NULL,
    request_hash text NOT NULL,
    due_minor bigint CHECK (due_minor >= 0),
    due_currency char(3),
    confirmed_cash_minor bigint CHECK (confirmed_cash_minor >= 0),
    confirmed_currency char(3),
    applied_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,event_id),
    FOREIGN KEY (tenant_id,event_id) REFERENCES delivery_attempts(tenant_id,event_id),
    FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships(tenant_id,user_id),
    CHECK (CASE WHEN coalesce(confirmed_cash_minor,0)>0 THEN confirmed_currency IS NOT NULL
                ELSE confirmed_currency IS NULL END)
);
