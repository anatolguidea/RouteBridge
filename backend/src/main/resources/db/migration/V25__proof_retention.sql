ALTER TABLE tenants
    ADD COLUMN proof_retention_days integer CHECK (proof_retention_days BETWEEN 7 AND 3650),
    ADD COLUMN proof_retention_version integer NOT NULL DEFAULT 1;

ALTER TABLE proof_intents
    ADD COLUMN uploaded_at timestamptz,
    ADD COLUMN retention_hold_at timestamptz,
    ADD COLUMN erase_requested_at timestamptz,
    ADD COLUMN erase_retry_at timestamptz,
    ADD COLUMN erased_at timestamptz,
    ADD CONSTRAINT proof_erasure_state CHECK (
        (erase_requested_at IS NULL AND erase_retry_at IS NULL AND erased_at IS NULL)
        OR (erase_requested_at IS NOT NULL AND retention_hold_at IS NULL AND
            ((erased_at IS NULL AND erase_retry_at IS NOT NULL)
             OR (erased_at IS NOT NULL AND erase_retry_at IS NULL AND sha256 IS NULL)))
    );

WITH uploads AS (
    SELECT tenant_id, target_id, min(created_at) uploaded_at
    FROM audit_log WHERE action='PROOF_UPLOADED' GROUP BY tenant_id, target_id
)
UPDATE proof_intents p SET uploaded_at=coalesce(
    (SELECT uploaded_at FROM uploads a WHERE (a.tenant_id,a.target_id)=(p.tenant_id,p.id)),
    statement_timestamp())
WHERE p.sha256 IS NOT NULL;

CREATE INDEX proof_retention_lookup ON proof_intents(tenant_id, uploaded_at, id)
    WHERE uploaded_at IS NOT NULL AND retention_hold_at IS NULL AND erase_requested_at IS NULL;
CREATE INDEX proof_erase_work ON proof_intents(erase_retry_at, tenant_id, id)
    WHERE erased_at IS NULL AND erase_requested_at IS NOT NULL;
