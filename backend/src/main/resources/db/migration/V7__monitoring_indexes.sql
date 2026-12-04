CREATE INDEX outbox_pending_created ON outbox (created_at) WHERE state='PENDING';
CREATE INDEX execution_events_reconcile ON execution_events (tenant_id,event_id) WHERE result='RECONCILE';
