ALTER TABLE source_projection_feed ADD COLUMN retry_at timestamptz;

CREATE INDEX source_projection_ready_order ON source_projection_feed
    (tenant_id, connection_id, (coalesce(retry_at, created_at)), id) WHERE acknowledged_at IS NULL;
DROP INDEX source_projection_pending;
