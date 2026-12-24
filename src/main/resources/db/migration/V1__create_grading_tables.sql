-- One row per grading a service asked for. request_id is the event id of the request, so a request that is delivered
-- again finds its row. payload and result hold the published events; both are deleted after the retention time.
CREATE TABLE writing_gradings (
    request_id UUID PRIMARY KEY,
    requester VARCHAR(40) NOT NULL,
    subject_id UUID NOT NULL,
    group_id UUID,
    user_id UUID NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'GRADED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    claimed_at TIMESTAMPTZ,
    -- The day whose allowance this grading used; NULL when it used none or gave it back.
    quota_day DATE,
    failure_code VARCHAR(60),
    result JSONB,
    correlation_id VARCHAR(128),
    trace_context VARCHAR,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    CHECK ((status IN ('GRADED', 'FAILED')) = (result IS NOT NULL AND completed_at IS NOT NULL)),
    CHECK (status <> 'PROCESSING' OR claimed_at IS NOT NULL)
);

CREATE INDEX idx_writing_gradings_due ON writing_gradings (next_attempt_at, created_at) WHERE status = 'PENDING';
CREATE INDEX idx_writing_gradings_claimed ON writing_gradings (claimed_at) WHERE status = 'PROCESSING';
CREATE INDEX idx_writing_gradings_completed ON writing_gradings (completed_at) WHERE completed_at IS NOT NULL;
CREATE INDEX idx_writing_gradings_user ON writing_gradings (user_id);

-- Essays graded per learner and day, for the requests that count against the daily allowance.
CREATE TABLE daily_usage (
    user_id UUID NOT NULL,
    usage_day DATE NOT NULL,
    used INTEGER NOT NULL CHECK (used >= 0),
    PRIMARY KEY (user_id, usage_day)
);

-- Read by the shared outbox relay. requester chooses the routing key; user_id lets an account deletion remove a result
-- that has not been published yet.
CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    requester VARCHAR(40) NOT NULL,
    user_id UUID NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    correlation_id VARCHAR(128),
    trace_context VARCHAR,
    published_at TIMESTAMPTZ,
    failed_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    retry_count INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(500)
);

CREATE INDEX idx_outbox_waiting ON outbox_events (next_attempt_at, created_at, id)
    WHERE published_at IS NULL AND failed_at IS NULL;
CREATE INDEX idx_outbox_published ON outbox_events (published_at) WHERE published_at IS NOT NULL;
CREATE INDEX idx_outbox_user ON outbox_events (user_id);

CREATE TABLE deleted_users (
    user_id UUID PRIMARY KEY,
    deleted_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE user_deletion_jobs (
    event_id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'DONE', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    claimed_at TIMESTAMPTZ,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ
);

CREATE INDEX idx_user_deletion_jobs_open ON user_deletion_jobs (status, claimed_at, created_at)
    WHERE status IN ('PENDING', 'PROCESSING');
