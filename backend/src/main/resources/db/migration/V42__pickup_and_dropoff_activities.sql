alter table route_stops add column activity_type text not null default 'delivery'
    check (activity_type in ('delivery','pickup','dropoff')),
    add column pickup_stop_id uuid,
    add constraint planned_pickup_fk foreign key (tenant_id,pickup_stop_id) references route_stops(tenant_id,id)
        deferrable initially deferred,
    add constraint planned_activity_pair check ((activity_type='dropoff')=(pickup_stop_id is not null)),
    add constraint planned_pickup_one_dropoff unique (tenant_id,pickup_stop_id);

create or replace view route_stop_operation as
select s.tenant_id,s.id,s.delivery_id,s.route_id,s.active,r.published_at,
    dep.departed_at,started.started_at,
    case when a.outcome is not null then a.outcome
         when not s.active and r.state='withdrawn' then 'withdrawn'
         when not s.active then 'inactive'
         when started.started_at is not null then 'at_stop'
         when dep.departed_at is not null then 'en_route'
         when r.loaded_at is not null and s.activity_type='dropoff' and pa.outcome is distinct from 'picked_up' then 'awaiting_pickup'
         when r.loaded_at is not null and s.activity_type='pickup' then 'pickup_ready'
         when r.loaded_at is not null then 'loaded'
         when r.accepted_at is not null then 'accepted'
         else 'allocated' end stage,
    case when s.returned_at is not null or onward.returned_at is not null then 'warehouse_returned'
         when a.outcome='delivered' or onward_outcome.outcome='delivered' then 'recipient'
         when (s.activity_type='pickup' and a.outcome is distinct from 'picked_up')
              or (s.activity_type='dropoff' and pa.outcome is distinct from 'picked_up') then 'sender'
         when r.loaded_at is null then 'warehouse'
         when s.active then 'courier'
         else 'unverified' end custody
from route_stops s
join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
left join route_stop_departures dep on (dep.tenant_id,dep.stop_id)=(s.tenant_id,s.id)
left join route_stop_service_starts started on (started.tenant_id,started.stop_id)=(s.tenant_id,s.id)
left join delivery_attempts a on (a.tenant_id,a.stop_id)=(s.tenant_id,s.id)
left join delivery_attempts pa on (pa.tenant_id,pa.stop_id)=(s.tenant_id,s.pickup_stop_id)
left join route_stops onward on (onward.tenant_id,onward.pickup_stop_id)=(s.tenant_id,s.id)
left join delivery_attempts onward_outcome on (onward_outcome.tenant_id,onward_outcome.stop_id)=(onward.tenant_id,onward.id);

alter table proof_intents drop constraint proof_receipt_identity,
    add constraint proof_receipt_identity check (
      (signer_first_name is null and signer_last_name is null and signer_role is null
        and (kind not in ('RECEIPT','HANDOVER') or erase_requested_at is not null))
      or (kind in ('RECEIPT','HANDOVER') and signer_first_name is not null and signer_last_name is not null
        and char_length(signer_first_name) between 1 and 80 and char_length(signer_last_name) between 1 and 80
        and ((kind='RECEIPT' and (signer_role is null or signer_role='pickup_sender'))
          or (kind='HANDOVER' and signer_role is not null and signer_role='warehouse_receiver'))));
