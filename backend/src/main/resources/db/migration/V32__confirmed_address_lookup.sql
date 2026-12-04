CREATE INDEX addresses_confirmed_structured_idx ON addresses (
    tenant_id, (components->>'locality'), (components->>'street'), (components->>'house_number')
) WHERE state='confirmed_pin' AND point IS NOT NULL;
