alter table tenants add column evidence_policy text not null default 'optional'
    check (evidence_policy in ('optional','signed_receipt','receipt_and_document'));
alter table route_stops add column evidence_policy text not null default 'optional'
    check (evidence_policy in ('optional','signed_receipt','receipt_and_document'));

create table delivery_confirmation (
    tenant_id uuid not null,
    event_id uuid not null,
    exception text check (exception in ('signer_unavailable','signature_refused','document_unavailable')),
    primary key (tenant_id,event_id),
    foreign key (tenant_id,event_id) references execution_events(tenant_id,event_id) on delete cascade
);

create table confirmation_files (
    tenant_id uuid not null,
    event_id uuid not null,
    proof_id uuid not null,
    kind text not null check (kind in ('RECEIPT','DOCUMENT')),
    sha256 text not null check (sha256 ~ '^[0-9a-f]{64}$'),
    primary key (tenant_id,proof_id),
    foreign key (tenant_id,event_id) references delivery_confirmation(tenant_id,event_id) on delete cascade
);
create index confirmation_files_event on confirmation_files(tenant_id,event_id);

create view delivery_documentation as
select c.tenant_id,c.event_id,c.exception,
    case when c.exception is not null then 'exception'
         when exists (select 1 from confirmation_files f
           left join proof_intents p on (p.tenant_id,p.id)=(f.tenant_id,f.proof_id)
             and p.sha256=f.sha256 and p.kind=f.kind and p.erase_requested_at is null
           where (f.tenant_id,f.event_id)=(c.tenant_id,c.event_id) and p.id is null)
           then 'pending'
         else 'complete' end status
from delivery_confirmation c;
