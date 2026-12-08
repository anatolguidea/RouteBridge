create or replace view delivery_documentation as
select c.tenant_id,c.event_id,coalesce(c.exception,case when proof.erased then 'proof_erased' end) exception,
    case when c.exception is not null or proof.erased then 'exception'
         when proof.pending then 'pending'
         else 'complete' end status
from delivery_confirmation c
left join lateral (
    select coalesce(bool_or(p.erase_requested_at is not null),false) erased,
        coalesce(bool_or(p.id is null or p.sha256 is distinct from f.sha256 or p.kind is distinct from f.kind),false) pending
    from confirmation_files f
    left join proof_intents p on (p.tenant_id,p.id)=(f.tenant_id,f.proof_id)
    where (f.tenant_id,f.event_id)=(c.tenant_id,c.event_id)
) proof on true;
