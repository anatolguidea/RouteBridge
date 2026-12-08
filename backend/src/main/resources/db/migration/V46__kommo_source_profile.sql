alter table connections
    drop constraint connections_provider_check,
    add constraint connections_provider_check check (provider in ('FILE','API','BITRIX24','AMOCRM','KOMMO')),
    drop constraint connections_adapter_profile_check,
    add constraint connections_adapter_profile_check check (adapter_profile in (
        'canonical-api','assisted-file','amocrm-lead-v4','kommo-lead-v4','bitrix-deal-classic',
        'onec-odata3-agent','onec-http-exchange','onec-assisted-file','generic-json-http-v1')),
    add constraint connections_kommo_profile_check check (
        (provider='KOMMO')=coalesce(adapter_profile='kommo-lead-v4',false));
