ALTER TABLE cash_transactions ADD COLUMN payment_method text
    CHECK (payment_method IN ('CASH','CARD','TRANSFER'));

CREATE INDEX cash_transactions_parent ON cash_transactions(tenant_id,parent_id)
    WHERE parent_id IS NOT NULL;

CREATE TABLE cash_verifications (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    collected_id uuid NOT NULL,
    ledger_revision bigint NOT NULL CHECK (ledger_revision >= 0),
    collected_minor bigint NOT NULL CHECK (collected_minor >= 0),
    handed_over_minor bigint NOT NULL CHECK (handed_over_minor >= 0 AND handed_over_minor <= collected_minor),
    actor_id uuid NOT NULL,
    note text NOT NULL,
    verified_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,id),
    UNIQUE (tenant_id,collected_id,ledger_revision),
    FOREIGN KEY (tenant_id,collected_id) REFERENCES cash_transactions(tenant_id,id),
    FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships(tenant_id,user_id)
);
