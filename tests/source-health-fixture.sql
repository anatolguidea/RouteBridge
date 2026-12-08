-- Synthetic fixture for the isolated database in the integration workflow.
WITH examples (subject, label, provider, status, age, remapped, configured) AS (
    VALUES
        ('dispecer@demo.routebridge.local', 'Current', 'BITRIX24', 'READY', 0, false, true),
        ('dispecer@demo.routebridge.local', 'Stale', 'BITRIX24', 'READY', 3000, false, true),
        ('dispecer@demo.routebridge.local', 'Remapped', 'AMOCRM', 'READY', 0, true, true),
        ('dispecer@demo.routebridge.local', 'First sync', 'KOMMO', 'CONNECTED', null, false, true),
        ('dispecer@demo.routebridge.local', 'Degraded', 'AMOCRM', 'DEGRADED', 0, false, true),
        ('dispecer@demo.routebridge.local', 'Reauthorize', 'AMOCRM', 'REAUTH_REQUIRED', 0, false, true),
        ('dispecer@demo.routebridge.local', 'Permission lost', 'BITRIX24', 'PERMISSION_LOST', 0, false, true),
        ('dispecer@demo.routebridge.local', 'Subscription expired', 'AMOCRM', 'SUBSCRIPTION_EXPIRED', 0, false, true),
        ('dispecer@demo.routebridge.local', 'Disabled', 'BITRIX24', 'DISABLED', 3000, false, true),
        ('dispecer@demo.routebridge.local', 'Unmapped', 'BITRIX24', 'CONNECTED', null, false, false),
        ('ops-integration@qa.routebridge.local', 'Other tenant', 'AMOCRM', 'READY', 0, false, true)
), target AS (
    SELECT m.tenant_id, e.*, md5('source-health-test:' || subject || ':' || label)::uuid id
    FROM examples e
    JOIN users u ON u.email=e.subject
    JOIN memberships m ON m.user_id=u.id AND m.role='OWNER'
), added AS (
    INSERT INTO connections(tenant_id,id,provider,external_account_id,name,status,last_success_at,last_attempt_at,adapter_profile)
    SELECT tenant_id,id,provider,id::text,'QA freshness ' || label,status,
           now() - age * interval '1 minute',now() + interval '1 day',
           CASE WHEN provider='KOMMO' THEN 'kommo-lead-v4' END
    FROM target
    ON CONFLICT (tenant_id,id) DO UPDATE
    SET status=excluded.status,last_success_at=excluded.last_success_at,last_attempt_at=excluded.last_attempt_at,
        provider=excluded.provider,adapter_profile=excluded.adapter_profile
    RETURNING tenant_id,id,last_success_at
)
INSERT INTO mapping_versions(tenant_id,connection_id,version,rules,created_at)
SELECT a.tenant_id,a.id,1,'{}',
       CASE WHEN t.remapped THEN now() + interval '1 second'
            ELSE coalesce(a.last_success_at,now()) - interval '1 minute' END
FROM added a JOIN target t ON (t.tenant_id,t.id)=(a.tenant_id,a.id)
WHERE t.configured
ON CONFLICT (tenant_id,connection_id,version) DO UPDATE SET created_at=excluded.created_at;
