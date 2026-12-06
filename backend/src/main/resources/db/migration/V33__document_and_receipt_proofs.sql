ALTER TABLE proof_intents
    ADD COLUMN loading_route_id uuid,
    ADD COLUMN signer_first_name text,
    ADD COLUMN signer_last_name text,
    DROP CONSTRAINT proof_one_context,
    DROP CONSTRAINT proof_kind_matches_media,
    ADD CONSTRAINT proof_one_context CHECK (num_nonnulls(attempt_id,reconciliation_event_id,loading_route_id)=1),
    ADD CONSTRAINT proof_loading_route_fk FOREIGN KEY (tenant_id,loading_route_id) REFERENCES route_versions(tenant_id,id),
    ADD CONSTRAINT proof_kind_matches_media CHECK (
        kind IN ('PHOTO','DOCUMENT') OR (kind IN ('SIGNATURE','RECEIPT') AND media_type='image/png')
    ),
    ADD CONSTRAINT proof_loading_document CHECK (loading_route_id IS NULL OR kind='DOCUMENT'),
    ADD CONSTRAINT proof_receipt_identity CHECK (
        (signer_first_name IS NULL AND signer_last_name IS NULL AND (kind<>'RECEIPT' OR erase_requested_at IS NOT NULL))
        OR (kind='RECEIPT' AND signer_first_name IS NOT NULL AND signer_last_name IS NOT NULL
            AND char_length(signer_first_name) BETWEEN 1 AND 80 AND char_length(signer_last_name) BETWEEN 1 AND 80)
    );

CREATE INDEX proof_loading_route_lookup ON proof_intents(tenant_id,loading_route_id,id)
    WHERE loading_route_id IS NOT NULL;
