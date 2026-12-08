create table route_stop_departures (
    tenant_id uuid not null,
    stop_id uuid not null,
    event_id uuid not null,
    departed_at timestamptz not null,
    primary key (tenant_id,stop_id),
    unique (tenant_id,event_id),
    foreign key (tenant_id,stop_id) references route_stops(tenant_id,id) on delete cascade,
    foreign key (tenant_id,event_id) references execution_events(tenant_id,event_id) on delete cascade
);

create view route_stop_operation as
select s.tenant_id,s.id,s.delivery_id,s.route_id,s.active,r.published_at,
    dep.departed_at,started.started_at,
    case when a.outcome is not null then a.outcome
         when not s.active and r.state='withdrawn' then 'withdrawn'
         when not s.active then 'inactive'
         when started.started_at is not null then 'at_stop'
         when dep.departed_at is not null then 'en_route'
         when r.loaded_at is not null then 'loaded'
         when r.accepted_at is not null then 'accepted'
         else 'allocated' end stage,
    case when s.returned_at is not null then 'warehouse_returned'
         when a.outcome='delivered' then 'recipient'
         when r.loaded_at is null then 'warehouse'
         when s.active then 'courier'
         else 'unverified' end custody
from route_stops s
join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
left join route_stop_departures dep on (dep.tenant_id,dep.stop_id)=(s.tenant_id,s.id)
left join route_stop_service_starts started on (started.tenant_id,started.stop_id)=(s.tenant_id,s.id)
left join delivery_attempts a on (a.tenant_id,a.stop_id)=(s.tenant_id,s.id);

create view delivery_operation as
select d.tenant_id,d.id,
    case when d.source_primary_id is not null then 'excluded'
         when d.execution_state<>'pending' then d.execution_state
         when d.eligibility_state<>'ready' then d.eligibility_state
         when op.active then op.stage else 'ready' end stage,
    coalesce(op.custody,'warehouse') custody
from deliveries d
left join lateral (
    select o.stage,o.custody,o.active from route_stop_operation o
    where (o.tenant_id,o.delivery_id)=(d.tenant_id,d.id)
      and (o.active or (d.execution_state<>'pending' and o.stage=d.execution_state))
    order by o.active desc,o.published_at desc,o.id
    limit 1
) op on true;
