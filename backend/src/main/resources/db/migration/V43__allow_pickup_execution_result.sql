alter table deliveries drop constraint deliveries_execution_state_check,
    add constraint deliveries_execution_state_check
        check (execution_state in ('pending','in_progress','delivered','picked_up','failed','rescheduled'));
