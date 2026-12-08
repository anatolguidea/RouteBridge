alter table jobs
    add column plan_queue_ms bigint,
    add column plan_proposal_ms bigint,
    add constraint jobs_plan_timings_check
        check ((plan_queue_ms is null or (kind = 'PLAN' and plan_queue_ms >= 0))
           and (plan_proposal_ms is null or (kind = 'PLAN' and plan_proposal_ms >= 0)));
