create index source_projection_pending_revision on source_projection_feed(tenant_id,connection_id,order_id,revision)
    where acknowledged_at is null;
