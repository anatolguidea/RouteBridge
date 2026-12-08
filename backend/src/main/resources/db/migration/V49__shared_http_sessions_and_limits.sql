create table spring_session (
    primary_id char(36) primary key,
    session_id char(36) not null unique,
    creation_time bigint not null,
    last_access_time bigint not null,
    max_inactive_interval integer not null,
    expiry_time bigint not null,
    principal_name varchar(100)
);
create index spring_session_expiration on spring_session(expiry_time);
create index spring_session_principal on spring_session(principal_name);

create table spring_session_attributes (
    session_primary_id char(36) not null references spring_session(primary_id) on delete cascade,
    attribute_name varchar(200) not null,
    attribute_bytes bytea not null,
    primary key (session_primary_id,attribute_name)
);

create table request_address_windows (
    window_start timestamptz not null,
    shard smallint not null check (shard between 0 and 63),
    scope text not null check (scope in ('LOGIN','MFA','INVITE','CALLBACK')),
    address_hash char(64) not null,
    used smallint not null check (used between 1 and 240),
    primary key (window_start,shard,scope,address_hash)
);
