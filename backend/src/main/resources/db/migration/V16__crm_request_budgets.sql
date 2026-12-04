CREATE TABLE crm_request_budgets (
    scope_key text PRIMARY KEY,
    next_request_ms bigint NOT NULL DEFAULT 0,
    blocked_until_ms bigint NOT NULL DEFAULT 0
);
