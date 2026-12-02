-- Statehelm PostgreSQL 16 Initial Schema (M1)

CREATE TABLE state_machines (
    arn                 TEXT PRIMARY KEY,
    name                TEXT NOT NULL UNIQUE,
    definition_json     JSONB NOT NULL,
    role_arn            TEXT NOT NULL,
    type                TEXT NOT NULL DEFAULT 'STANDARD' CHECK (type IN ('STANDARD', 'EXPRESS')),
    status              TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETING')),
    current_revision_id UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE state_machine_revisions (
    revision_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    state_machine_arn TEXT NOT NULL REFERENCES state_machines (arn) ON DELETE RESTRICT,
    definition_json   JSONB NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_sm_revisions_sm_created
    ON state_machine_revisions (state_machine_arn, created_at DESC);

ALTER TABLE state_machines
    ADD CONSTRAINT fk_state_machines_current_revision
        FOREIGN KEY (current_revision_id) REFERENCES state_machine_revisions (revision_id);

CREATE TABLE executions (
    arn               TEXT PRIMARY KEY,
    state_machine_arn TEXT NOT NULL REFERENCES state_machines (arn) ON DELETE RESTRICT,
    revision_id       UUID NOT NULL REFERENCES state_machine_revisions (revision_id) ON DELETE RESTRICT,
    name              TEXT NOT NULL,
    status            TEXT NOT NULL DEFAULT 'RUNNING'
                          CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'ABORTED')),
    input_json        JSONB NOT NULL,
    output_json       JSONB,
    error             TEXT,
    cause             TEXT,
    next_event_id     INT NOT NULL DEFAULT 1 CHECK (next_event_id >= 1),
    started_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    stopped_at        TIMESTAMPTZ,
    UNIQUE (state_machine_arn, name)
);

CREATE INDEX idx_executions_sm_started
    ON executions (state_machine_arn, started_at DESC, arn DESC);

CREATE INDEX idx_executions_sm_status_started
    ON executions (state_machine_arn, status, started_at DESC, arn DESC);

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

CREATE TABLE join_barriers (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_arn     TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    parent_state_name TEXT NOT NULL,
    next_state_name   TEXT,
    remaining_count   INT NOT NULL CHECK (remaining_count >= 0),
    status            TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'COMPLETED', 'FAILED')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_join_barriers_execution
    ON join_barriers (execution_arn);

CREATE TABLE join_barrier_results (
    barrier_id   UUID NOT NULL REFERENCES join_barriers (id) ON DELETE CASCADE,
    branch_index INT NOT NULL CHECK (branch_index >= 0),
    result_json  JSONB NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (barrier_id, branch_index)
);

CREATE TABLE step_jobs (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_arn TEXT NOT NULL REFERENCES executions (arn) ON DELETE CASCADE,
    branch_id     TEXT NOT NULL DEFAULT 'root',
    barrier_id    UUID REFERENCES join_barriers (id) ON DELETE CASCADE,
    branch_index  INT CHECK (branch_index IS NULL OR branch_index >= 0),
    state_name    TEXT NOT NULL,
    input_json    JSONB NOT NULL,
    retry_state   JSONB NOT NULL DEFAULT '{}'::jsonb,
    context_json  JSONB NOT NULL DEFAULT '{}'::jsonb,
    status        TEXT NOT NULL DEFAULT 'PENDING'
                      CHECK (status IN ('PENDING', 'IN_FLIGHT', 'WAITING_TOKEN', 'DONE')),
    available_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_until   TIMESTAMPTZ,
    attempt       INT NOT NULL DEFAULT 0,
    worker_id     TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK ((barrier_id IS NULL) = (branch_index IS NULL)),
    CHECK (status <> 'IN_FLIGHT' OR lease_until IS NOT NULL)
);

CREATE INDEX idx_step_jobs_pending
    ON step_jobs (available_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_step_jobs_inflight_lease
    ON step_jobs (lease_until)
    WHERE status = 'IN_FLIGHT';

CREATE INDEX idx_step_jobs_execution
    ON step_jobs (execution_arn);

CREATE INDEX idx_step_jobs_barrier
    ON step_jobs (barrier_id)
    WHERE barrier_id IS NOT NULL;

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

CREATE INDEX idx_task_tokens_timeout
    ON task_tokens (timeout_deadline)
    WHERE status = 'PENDING' AND timeout_deadline IS NOT NULL;

CREATE INDEX idx_task_tokens_heartbeat
    ON task_tokens (heartbeat_deadline)
    WHERE status = 'PENDING' AND heartbeat_deadline IS NOT NULL;
