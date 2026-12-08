alter table sync_items
    add column delivery_key text not null default 'main',
    drop constraint sync_items_pkey,
    add primary key (tenant_id,job_id,external_id,delivery_key);
