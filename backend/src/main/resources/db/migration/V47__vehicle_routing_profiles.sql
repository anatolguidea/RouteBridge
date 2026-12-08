alter table vehicles add column routing_profile text not null default 'default'
    check (routing_profile ~ '^[a-z][a-z0-9_-]{0,30}$');
