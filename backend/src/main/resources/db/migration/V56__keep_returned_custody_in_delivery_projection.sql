create or replace view delivery_operation as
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
      and (o.active or o.custody='warehouse_returned' or (d.execution_state<>'pending' and o.stage=d.execution_state))
    order by o.active desc,o.published_at desc,o.id
    limit 1
) op on true;
