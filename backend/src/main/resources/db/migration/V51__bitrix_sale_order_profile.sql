alter table connections
    drop constraint connections_adapter_profile_check,
    add constraint connections_adapter_profile_check check (adapter_profile in (
        'canonical-api','assisted-file','amocrm-lead-v4','kommo-lead-v4','bitrix-deal-classic',
        'bitrix-deal-rest-v3','bitrix-lead-rest-v3','bitrix-spa-rest-v3','bitrix-sale-orders',
        'onec-odata3-agent','onec-http-exchange','onec-assisted-file','generic-json-http-v1')),
    drop constraint connections_bitrix_entity_check,
    add constraint connections_bitrix_entity_check check (
        case coalesce(adapter_profile,'')
          when 'bitrix-deal-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not distinct from 2
          when 'bitrix-lead-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not distinct from 1
          when 'bitrix-spa-rest-v3' then provider='BITRIX24' and crm_entity_type_id is not null and crm_entity_type_id>=128
          when 'bitrix-sale-orders' then provider='BITRIX24' and crm_entity_type_id is not distinct from 0
          else crm_entity_type_id is null
        end);
