ALTER TABLE outbox ADD COLUMN projection_field text;

UPDATE outbox o SET projection_field = (
    SELECT m.rules->>'result_field'
    FROM mapping_versions m
    WHERE m.tenant_id=o.tenant_id AND m.connection_id=o.connection_id AND m.created_at<=o.created_at
    ORDER BY m.version DESC LIMIT 1
);

UPDATE outbox o SET state='CANCELLED'
FROM connections c
WHERE c.tenant_id=o.tenant_id AND c.id=o.connection_id AND c.status='DISABLED' AND o.state='PENDING';

UPDATE outbox o SET state='SUPERSEDED'
WHERE o.state='PENDING' AND EXISTS (
    SELECT 1 FROM outbox newer
    WHERE newer.tenant_id=o.tenant_id AND newer.connection_id=o.connection_id AND newer.delivery_id=o.delivery_id
      AND newer.desired_version>o.desired_version
);
