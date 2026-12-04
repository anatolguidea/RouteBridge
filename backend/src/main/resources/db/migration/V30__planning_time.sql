CREATE TABLE planning_time_sessions (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    plan_date date NOT NULL,
    replaces_route_id uuid,
    started_by uuid NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    cancelled_at timestamptz,
    published_plan_id uuid,
    PRIMARY KEY (tenant_id,id),
    UNIQUE (tenant_id,published_plan_id),
    FOREIGN KEY (tenant_id,replaces_route_id) REFERENCES route_versions(tenant_id,id),
    FOREIGN KEY (tenant_id,started_by) REFERENCES memberships(tenant_id,user_id),
    FOREIGN KEY (tenant_id,published_plan_id) REFERENCES planning_jobs(tenant_id,id),
    CHECK (cancelled_at IS NULL OR published_plan_id IS NULL)
);

CREATE UNIQUE INDEX planning_time_active_scope
    ON planning_time_sessions(tenant_id,plan_date,replaces_route_id) NULLS NOT DISTINCT
    WHERE cancelled_at IS NULL AND published_plan_id IS NULL;

ALTER TABLE planning_jobs ADD COLUMN planning_time_session_id uuid,
    ADD FOREIGN KEY (tenant_id,planning_time_session_id) REFERENCES planning_time_sessions(tenant_id,id);
