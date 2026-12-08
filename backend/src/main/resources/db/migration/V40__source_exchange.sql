alter table connections
    add column source_detected_schema_hash text,
    add column source_agent_version text,
    add column source_agent_queue integer check (source_agent_queue>=0);

create table source_projection_feed (
    tenant_id uuid not null,
    id uuid not null,
    connection_id uuid not null,
    order_id uuid not null,
    revision bigint not null check (revision>0),
    external_id text not null,
    payload jsonb not null,
    created_at timestamptz not null default now(),
    acknowledged_at timestamptz,
    primary key (tenant_id,id),
    unique (tenant_id,connection_id,order_id,revision),
    foreign key (tenant_id,connection_id) references connections(tenant_id,id),
    foreign key (tenant_id,order_id) references orders(tenant_id,id)
);
create index source_projection_pending on source_projection_feed(tenant_id,connection_id,created_at,id) where acknowledged_at is null;
create index crm_projection_source_order on outbox(tenant_id,connection_id,(payload->>'external_id'),desired_version desc);
