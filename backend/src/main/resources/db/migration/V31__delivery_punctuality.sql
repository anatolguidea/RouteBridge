ALTER TABLE route_stops
    ADD COLUMN window_rule_snapshot text,
    ADD COLUMN window_start_at timestamptz,
    ADD COLUMN window_end_at timestamptz,
    ADD CHECK (
        (window_rule_snapshot IS NULL AND window_start_at IS NULL AND window_end_at IS NULL)
        OR (window_rule_snapshot IS NOT NULL AND window_rule_snapshot IN ('service_start','service_end')
            AND window_start_at IS NOT NULL AND window_end_at IS NOT NULL AND window_end_at >= window_start_at)
    );

WITH planned AS (
    SELECT r.tenant_id,r.id route_id,item->>'id' delivery_id,
        p.snapshot#>>ARRAY['review','stops',item->>'id','window_rule'] rule,
        (p.snapshot->>'horizon_start_utc')::timestamptz horizon,
        (item->>'earliest')::integer earliest,(item->>'latest')::integer latest,
        (item->>'service_seconds')::integer service_seconds
    FROM route_versions r
    JOIN planning_jobs p ON (p.tenant_id,p.id)=(r.tenant_id,r.plan_id)
    CROSS JOIN LATERAL jsonb_array_elements(p.snapshot->'stops') item
), windows AS (
    SELECT tenant_id,route_id,delivery_id,rule,
        horizon + earliest*interval '1 second' window_start,
        horizon + (latest + CASE WHEN rule='service_end' THEN service_seconds ELSE 0 END)*interval '1 second' window_end
    FROM planned WHERE rule IN ('service_start','service_end')
)
UPDATE route_stops s SET window_rule_snapshot=w.rule,window_start_at=w.window_start,window_end_at=w.window_end
FROM windows w
WHERE (s.tenant_id,s.route_id,s.delivery_id::text)=(w.tenant_id,w.route_id,w.delivery_id)
    AND w.window_end >= w.window_start;

CREATE TABLE route_stop_service_starts (
    tenant_id uuid NOT NULL,
    stop_id uuid NOT NULL,
    event_id uuid NOT NULL,
    started_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id,stop_id),
    UNIQUE (tenant_id,event_id),
    FOREIGN KEY (tenant_id,stop_id) REFERENCES route_stops(tenant_id,id),
    FOREIGN KEY (tenant_id,event_id) REFERENCES execution_events(tenant_id,event_id)
);

CREATE VIEW delivery_punctuality WITH (security_invoker=true) AS
SELECT a.tenant_id,a.id attempt_id,r.route_date,
    s.window_rule_snapshot,s.window_start_at,s.window_end_at,
    started.started_at service_started_at,observed.observed_at,
    CASE
        WHEN s.window_rule_snapshot IS NULL THEN 'MISSING_WINDOW'
        WHEN observed.observed_at IS NULL THEN 'MISSING_START'
        WHEN observed.observed_at > observed.received_at + interval '5 minutes'
            OR observed.observed_at < r.published_at - interval '5 minutes'
            OR (s.window_rule_snapshot='service_start' AND observed.observed_at > a.occurred_at)
            THEN 'UNRELIABLE_TIME'
        WHEN observed.observed_at < s.window_start_at THEN 'EARLY'
        WHEN observed.observed_at > s.window_end_at THEN 'LATE'
        ELSE 'ON_TIME'
    END status
FROM delivery_attempts a
JOIN route_stops s ON (s.tenant_id,s.id)=(a.tenant_id,a.stop_id)
JOIN route_versions r ON (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
JOIN execution_events finished ON (finished.tenant_id,finished.event_id)=(a.tenant_id,a.event_id)
LEFT JOIN route_stop_service_starts started ON (started.tenant_id,started.stop_id)=(s.tenant_id,s.id)
LEFT JOIN execution_events start_event ON (start_event.tenant_id,start_event.event_id)=(started.tenant_id,started.event_id)
CROSS JOIN LATERAL (SELECT
    CASE s.window_rule_snapshot WHEN 'service_start' THEN started.started_at WHEN 'service_end' THEN a.occurred_at END observed_at,
    CASE s.window_rule_snapshot WHEN 'service_start' THEN start_event.received_at WHEN 'service_end' THEN finished.received_at END received_at
) observed
WHERE a.outcome='delivered';
