alter table connections drop constraint connections_adapter_profile_check,
    add constraint connections_adapter_profile_check check (adapter_profile in (
        'canonical-api','assisted-file','amocrm-lead-v4','bitrix-deal-classic',
        'onec-odata3-agent','onec-http-exchange','onec-assisted-file','generic-json-http-v1'));
