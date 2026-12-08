ALTER TABLE delivery_attempts ADD COLUMN applied_revision integer;

WITH historical_order AS (
    SELECT a.tenant_id, a.id, row_number() OVER (
        PARTITION BY a.tenant_id, a.delivery_id
        ORDER BY coalesce(r.applied_at, e.received_at), a.id
    )::integer AS revision
    FROM delivery_attempts a
    JOIN execution_events e ON (e.tenant_id, e.event_id) = (a.tenant_id, a.event_id)
    LEFT JOIN reconciliation_applications r ON (r.tenant_id, r.event_id) = (a.tenant_id, a.event_id)
)
UPDATE delivery_attempts a SET applied_revision = h.revision
FROM historical_order h WHERE (a.tenant_id, a.id) = (h.tenant_id, h.id);

ALTER TABLE delivery_attempts ALTER COLUMN applied_revision SET NOT NULL;
ALTER TABLE delivery_attempts ADD CONSTRAINT delivery_attempt_revision_positive CHECK (applied_revision > 0);
CREATE UNIQUE INDEX delivery_attempts_applied_revision ON delivery_attempts (tenant_id, delivery_id, applied_revision);
DROP INDEX delivery_attempts_history;
