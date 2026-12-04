CREATE TABLE crm_mapping_previews (
    tenant_id uuid NOT NULL, connection_id uuid NOT NULL, actor_id uuid NOT NULL,
    baseline_hash text NOT NULL, schema_hash text NOT NULL, mapping_hash text NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id,connection_id,actor_id),
    FOREIGN KEY (tenant_id,connection_id) REFERENCES connections ON DELETE CASCADE,
    FOREIGN KEY (tenant_id,actor_id) REFERENCES memberships ON DELETE CASCADE
);
