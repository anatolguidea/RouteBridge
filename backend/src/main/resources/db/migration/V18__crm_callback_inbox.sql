ALTER TABLE inbox ADD COLUMN target_ids jsonb NOT NULL DEFAULT '[]';
ALTER TABLE inbox ADD COLUMN processed_at timestamptz;
UPDATE inbox SET processed_at=received_at;
CREATE INDEX inbox_pending_connection ON inbox (tenant_id,connection_id,received_at,dedupe_key)
    WHERE processed_at IS NULL;
CREATE INDEX inbox_processed_at ON inbox (processed_at) WHERE processed_at IS NOT NULL;

ALTER TABLE connections ADD COLUMN crm_full_sync_requested boolean NOT NULL DEFAULT false;
