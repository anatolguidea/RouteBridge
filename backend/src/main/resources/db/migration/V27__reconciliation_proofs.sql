ALTER TABLE proof_intents ALTER COLUMN attempt_id DROP NOT NULL,
    ADD COLUMN reconciliation_event_id uuid,
    ADD CONSTRAINT proof_one_context CHECK (num_nonnulls(attempt_id,reconciliation_event_id)=1),
    ADD CONSTRAINT proof_reconciliation_event_fk FOREIGN KEY (tenant_id,reconciliation_event_id)
        REFERENCES execution_events(tenant_id,event_id);

CREATE INDEX proof_attempt_lookup ON proof_intents(tenant_id,attempt_id,id) WHERE attempt_id IS NOT NULL;
CREATE INDEX proof_reconciliation_lookup ON proof_intents(tenant_id,reconciliation_event_id,id)
    WHERE reconciliation_event_id IS NOT NULL;
