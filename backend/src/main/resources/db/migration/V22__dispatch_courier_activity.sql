create index execution_events_route_activity
    on execution_events (tenant_id, route_id, received_at desc)
    where result = 'ACCEPTED';
