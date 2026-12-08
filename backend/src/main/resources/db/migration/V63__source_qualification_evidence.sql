alter table connections
    add column qualification_revision text check (qualification_revision ~ '^[a-f0-9]{64}$'),
    add column qualification_evidence_sha256 text check (qualification_evidence_sha256 ~ '^[a-f0-9]{64}$'),
    add column qualification_recorded_at timestamptz;

update connections set qualification='unqualified' where qualification<>'unqualified';

alter table connections
    add constraint connection_qualification_evidence check (qualification='unqualified' or (
        qualification_revision is not null and qualification_evidence_sha256 is not null and qualification_recorded_at is not null));

create or replace view source_profiles as
select c.tenant_id,c.id,versioned.profile,c.adapter_version,
       case when valid.recorded then c.qualification else 'unqualified' end qualification,
       c.source_schema_hash,c.source_last_heartbeat,
       m.version mapping_version,coalesce(m.schema_hash,c.source_schema_hash) schema_fingerprint,
       versioned.revision qualification_revision,versioned.blocker qualification_blocker,
       case when valid.recorded then c.qualification_evidence_sha256 end qualification_evidence_sha256,
       case when valid.recorded then c.qualification_recorded_at end qualification_recorded_at
from connections c join tenants t on t.id=c.tenant_id
left join lateral (
    select version,schema_hash from mapping_versions
    where tenant_id=c.tenant_id and connection_id=c.id order by version desc limit 1
) m on true
cross join lateral (
    select coalesce(c.adapter_profile,case c.provider when 'API' then 'canonical-api'
        when 'FILE' then 'assisted-file' when 'AMOCRM' then 'amocrm-lead-v4' when 'BITRIX24' then 'bitrix-deal-classic' end) profile,
        encode(sha256(convert_to(jsonb_build_array(c.tenant_id,c.id,c.adapter_profile,c.adapter_version,
            c.crm_entity_type_id,c.external_account_id,c.domain,c.source_origin,m.version,m.schema_hash,c.source_schema_hash,
            c.source_detected_schema_hash,c.source_agent_version,t.timezone,extract(epoch from c.checked_at))::text,'UTF8')),'hex') revision,
        case when c.status='DISABLED' then 'SOURCE_QUALIFICATION_DISABLED'
             when (c.provider in ('BITRIX24','AMOCRM','KOMMO') or c.adapter_profile='generic-json-http-v1')
                  and m.version is null then 'SOURCE_QUALIFICATION_MAPPING_REQUIRED'
             when c.adapter_profile in ('onec-odata3-agent','onec-http-exchange') and
                  ((c.adapter_profile='onec-odata3-agent' and c.source_schema_hash is null)
                   or c.source_detected_schema_hash is distinct from c.source_schema_hash)
                  then 'SOURCE_QUALIFICATION_SCHEMA_REQUIRED'
        end blocker
) versioned
cross join lateral (
    select versioned.blocker is null and c.qualification<>'unqualified' and c.qualification_revision=versioned.revision recorded
) valid;
