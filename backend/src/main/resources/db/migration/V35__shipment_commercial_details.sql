ALTER TABLE deliveries ADD COLUMN commercial jsonb NOT NULL DEFAULT '{}',
    ADD COLUMN commercial_hash text;
ALTER TABLE route_stops ADD COLUMN commercial_snapshot jsonb;

CREATE TABLE shipment_items (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    position integer NOT NULL CHECK (position > 0),
    source_line_id text NOT NULL,
    sku text,
    name text NOT NULL,
    quantity numeric(18,6) NOT NULL CHECK (quantity > 0),
    allocated_quantity numeric(18,6) NOT NULL CHECK (allocated_quantity > 0 AND allocated_quantity <= quantity),
    unit text NOT NULL,
    package_count integer CHECK (package_count >= 0),
    weight_grams bigint CHECK (weight_grams >= 0),
    volume_cm3 bigint CHECK (volume_cm3 >= 0),
    dimensions_mm jsonb,
    PRIMARY KEY (tenant_id,delivery_id,source_line_id),
    UNIQUE (tenant_id,delivery_id,position),
    FOREIGN KEY (tenant_id,delivery_id) REFERENCES deliveries(tenant_id,id) ON DELETE CASCADE
);
