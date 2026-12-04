alter table jobs
    add column plan_phase text,
    add column plan_phase_started_at timestamptz,
    add constraint jobs_plan_phase_check
        check (plan_phase is null or (kind = 'PLAN' and plan_phase in ('PREPARING', 'MATRIX', 'SOLVER', 'VALIDATION'))),
    add constraint jobs_plan_phase_started_check
        check ((plan_phase is null) = (plan_phase_started_at is null));
