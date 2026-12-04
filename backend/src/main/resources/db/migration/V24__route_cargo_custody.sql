alter table route_stops
    add column planned_grams bigint check (planned_grams >= 0),
    add column returned_at timestamptz;

with original_load as (
    select r.tenant_id, r.id route_id, entry->>'id' delivery_id,
           case when jsonb_typeof(entry->'grams') = 'number' then (entry->>'grams')::numeric end grams
    from route_versions r
    join planning_jobs p on (p.tenant_id,p.id) = (r.tenant_id,r.plan_id)
    cross join lateral jsonb_array_elements(
        case when jsonb_typeof(p.snapshot->'stops') = 'array' then p.snapshot->'stops' else '[]'::jsonb end
    ) entry
)
update route_stops s set planned_grams = w.grams::bigint
from original_load w
where (s.tenant_id,s.route_id,s.delivery_id::text) = (w.tenant_id,w.route_id,w.delivery_id)
  and w.grams between 0 and 9223372036854775807 and trunc(w.grams) = w.grams;

update route_stops s set returned_at = returns.recorded_at
from (
    select tenant_id,target_id,min(created_at) recorded_at from audit_log
    where action = 'STOP_RETURNED' group by tenant_id,target_id
) returns
where (s.tenant_id,s.id) = (returns.tenant_id,returns.target_id);
