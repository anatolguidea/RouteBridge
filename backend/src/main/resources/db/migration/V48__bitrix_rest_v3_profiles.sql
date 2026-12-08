alter table connections
    add column crm_entity_type_id integer,
    drop constraint connections_adapter_profile_check,
    add constraint connections_adapter_profile_check check (adapter_profile in (
        'canonical-api','assisted-file','amocrm-lead-v4','kommo-lead-v4','bitrix-deal-classic',
        'bitrix-deal-rest-v3','bitrix-lead-rest-v3','bitrix-spa-rest-v3',
        'onec-odata3-agent','onec-http-exchange','onec-assisted-file','generic-json-http-v1')),
    add constraint connections_bitrix_entity_check check (
        case coalesce(adapter_profile,'')
          when 'bitrix-deal-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not distinct from 2
          when 'bitrix-lead-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not distinct from 1
          when 'bitrix-spa-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not null and crm_entity_type_id>=128
          else crm_entity_type_id is null
        end),
    drop constraint connections_tenant_id_provider_external_account_id_key;

create unique index connections_source_identity on connections(tenant_id,provider,external_account_id,
    coalesce(crm_entity_type_id,case when provider='BITRIX24' then 2 else 0 end));
