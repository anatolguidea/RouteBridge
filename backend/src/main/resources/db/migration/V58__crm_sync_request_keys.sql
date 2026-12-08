create table crm_sync_request_keys (
    tenant_id uuid not null,
    connection_id uuid not null,
    request_key text not null check (request_key ~ '^[A-Za-z0-9._:-]{1,160}$'),
    job_id uuid not null,
    primary key (tenant_id, connection_id, request_key),
    foreign key (tenant_id, connection_id) references connections (tenant_id, id) on delete cascade,
    foreign key (tenant_id, job_id) references jobs (tenant_id, id) on delete cascade
);
