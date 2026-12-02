-- Statehelm PostgreSQL 16 Initial Schema (M1)

CREATE TABLE state_machines (
    arn             TEXT PRIMARY KEY,
    name            TEXT NOT NULL UNIQUE,
    definition_json JSONB NOT NULL,
    role_arn        TEXT NOT NULL,
    type            TEXT NOT NULL DEFAULT 'STANDARD' CHECK (type IN ('STANDARD', 'EXPRESS')),
    status          TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETING')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE executions (
    arn               TEXT PRIMARY KEY,
    state_machine_arn TEXT NOT NULL REFERENCES state_machines (arn) ON DELETE CASCADE,
    name              TEXT NOT NULL,
    status            TEXT NOT NULL DEFAULT 'RUNNING'
                          CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'ABORTED')),
    input_json        JSONB NOT NULL,
    output_json       JSONB,
    error             TEXT,
    cause             TEXT,
    started_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    stopped_at        TIMESTAMPTZ,
    UNIQUE (state_machine_arn, name)
);

CREATE INDEX idx_executions_sm_started
    ON executions (state_machine_arn, started_at DESC);

CREATE INDEX idx_executions_sm_status_started
    ON executions (state_machine_arn, status, started_at DESC);

CREATE TABLE execution_events (
    id                BIGSERIAL PRIMARY KEY,
    execution_arn     TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    event_id          INT NOT NULL,
    previous_event_id INT NOT NULL DEFAULT 0,
    type              TEXT NOT NULL,
    details_json      JSONB NOT NULL DEFAULT '{}'::jsonb,
    timestamp         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (execution_arn, event_id)
);

CREATE TABLE step_jobs (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_arn TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    branch_id     TEXT NOT NULL DEFAULT 'root',
    state_name    TEXT NOT NULL,
    input_json    JSONB NOT NULL,
    status        TEXT NOT NULL DEFAULT 'PENDING'
                      CHECK (status IN ('PENDING', 'IN_FLIGHT', 'WAITING_TOKEN', 'DONE')),
    available_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_until   TIMESTAMPTZ,
    attempt       INT NOT NULL DEFAULT 0,
    worker_id     TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_step_jobs_pending
    ON step_jobs (available_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_step_jobs_inflight_lease
    ON step_jobs (lease_until)
    WHERE status = 'IN_FLIGHT';

CREATE INDEX idx_step_jobs_execution
    ON step_jobs (execution_arn);

CREATE TABLE join_barriers (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_arn     TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    parent_state_name TEXT NOT NULL,
    next_state_name   TEXT,
    remaining_count   INT NOT NULL CHECK (remaining_count >= 0),
    results_json      JSONB NOT NULL DEFAULT '[]'::jsonb,
    status            TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'COMPLETED', 'FAILED')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_join_barriers_execution
    ON join_barriers (execution_arn);

CREATE TABLE task_tokens (
    token              TEXT PRIMARY KEY,
    step_job_id        UUID NOT NULL REFERENCES step_jobs (id) ON DELETE CASCADE,
    execution_arn      TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    heartbeat_deadline TIMESTAMPTZ,
    timeout_deadline   TIMESTAMPTZ,
    status             TEXT NOT NULL DEFAULT 'PENDING'
                           CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT')),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_task_tokens_deadlines
    ON task_tokens (timeout_deadline, heartbeat_deadline)
    WHERE status = 'PENDING';
