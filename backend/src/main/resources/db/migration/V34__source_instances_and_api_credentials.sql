ALTER TABLE connections
    ADD COLUMN source_instance_key text,
    ADD COLUMN source_origin text,
    ADD CONSTRAINT configured_file_source CHECK (
        (source_instance_key IS NULL AND source_origin IS NULL)
        OR (provider='FILE' AND source_instance_key IS NOT NULL
            AND source_instance_key ~ '^[a-z0-9][a-z0-9._-]{0,79}$')
    );

CREATE UNIQUE INDEX configured_source_key ON connections(tenant_id,source_instance_key)
    WHERE source_instance_key IS NOT NULL;

CREATE TABLE api_credentials (
    tenant_id uuid NOT NULL,
    connection_id uuid NOT NULL,
    generation integer NOT NULL CHECK (generation > 0),
    key_hash text NOT NULL UNIQUE CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz,
    revoked_at timestamptz,
    PRIMARY KEY (tenant_id,connection_id,generation),
    FOREIGN KEY (tenant_id,connection_id) REFERENCES connections(tenant_id,id)
);
INSERT INTO api_credentials(tenant_id,connection_id,generation,key_hash,revoked_at)
    SELECT tenant_id,id,1,key_hash,CASE WHEN status='DISABLED' THEN now() END
    FROM connections WHERE provider='API' AND key_hash IS NOT NULL;
