ALTER TABLE addresses ADD COLUMN source_match_key text GENERATED ALWAYS AS (
    btrim(regexp_replace(lower(translate(normalize(raw_text,NFC),
        'ăâîșşțţĂÂÎȘŞȚŢёЁАБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ',
        'aaissttaaissttееабвгдежзийклмнопрстуфхцчшщъыьэюя')),'[[:space:].,]+',' ','g'))
) STORED;

ALTER TABLE deliveries ADD COLUMN source_primary_id uuid,
    ADD CONSTRAINT delivery_source_primary_fk FOREIGN KEY (tenant_id,source_primary_id) REFERENCES deliveries(tenant_id,id),
    ADD CONSTRAINT delivery_source_primary_distinct CHECK (source_primary_id IS NULL OR source_primary_id<>id);
CREATE INDEX delivery_source_primary_lookup ON deliveries(tenant_id,source_primary_id) WHERE source_primary_id IS NOT NULL;
CREATE INDEX order_source_match_lookup ON orders(tenant_id,external_id);

CREATE TABLE distinct_delivery_sources (
    tenant_id uuid NOT NULL, first_id uuid NOT NULL, second_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,first_id,second_id), CHECK (first_id<second_id),
    FOREIGN KEY (tenant_id,first_id) REFERENCES deliveries(tenant_id,id),
    FOREIGN KEY (tenant_id,second_id) REFERENCES deliveries(tenant_id,id)
);
