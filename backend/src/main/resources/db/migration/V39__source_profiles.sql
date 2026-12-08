alter table connections
    add column adapter_profile text check (adapter_profile in (
        'canonical-api','assisted-file','amocrm-lead-v4','bitrix-deal-classic',
        'onec-odata3-agent','onec-http-exchange','onec-assisted-file')),
    add column adapter_version integer not null default 1 check (adapter_version>0),
    add column qualification text not null default 'unqualified'
        check (qualification in ('unqualified','fixture_verified','qualified')),
    add column source_schema_hash text,
    add column source_last_heartbeat timestamptz;

update connections set adapter_profile=case provider
    when 'API' then 'canonical-api' when 'FILE' then 'assisted-file'
    when 'AMOCRM' then 'amocrm-lead-v4' when 'BITRIX24' then 'bitrix-deal-classic' end;

create view source_profiles as
select c.tenant_id,c.id,
       coalesce(c.adapter_profile,case c.provider
          when 'API' then 'canonical-api' when 'FILE' then 'assisted-file'
          when 'AMOCRM' then 'amocrm-lead-v4' when 'BITRIX24' then 'bitrix-deal-classic' end) profile,
       c.adapter_version,c.qualification,c.source_schema_hash,c.source_last_heartbeat
from connections c;

alter table connections add column crm_delta_through timestamptz,add column crm_reconciled_at timestamptz;
