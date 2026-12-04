create index audit_delivery_history on audit_log (tenant_id, target_id, created_at desc, id desc)
    where action in ('DELIVERY_IMPORTED','DELIVERY_SOURCE_UPDATED','DELIVERY_SOURCE_ADDRESS_CHANGED','DELIVERY_SOURCE_CANCELLED',
                     'DELIVERY_SOURCE_FILTERED','ADDRESS_CONFIRMED','DELIVERY_RESCHEDULED','STOP_RETURNED','ROUTE_WITHDRAWN');
create index delivery_attempts_history on delivery_attempts (tenant_id, delivery_id);
create index route_stops_delivery_history on route_stops (tenant_id, delivery_id);
