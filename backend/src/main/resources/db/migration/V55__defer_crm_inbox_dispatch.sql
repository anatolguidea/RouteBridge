alter table connections add column crm_inbox_requested boolean not null default false;

update connections c set crm_inbox_requested=true
where c.status<>'DISABLED' and exists (
    select 1 from inbox i where i.tenant_id=c.tenant_id and i.connection_id=c.id and i.processed_at is null
);

create index connections_crm_inbox_requested on connections (tenant_id,id) where crm_inbox_requested;
