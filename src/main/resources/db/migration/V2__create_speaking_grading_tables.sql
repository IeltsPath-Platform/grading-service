-- One row per Speaking grading a service asked for; the same life as a row of writing_gradings, without an allowance:
-- the service that asks counts its own learners' practice.
CREATE TABLE speaking_gradings (
    request_id UUID PRIMARY KEY,
    requester VARCHAR(40) NOT NULL,
    subject_id UUID NOT NULL,
    group_id UUID,
    user_id UUID NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'GRADED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- Renewed while the grading is worked on, so a long one is not taken over.
    claimed_at TIMESTAMPTZ,
    failure_code VARCHAR(60),
    result JSONB,
    correlation_id VARCHAR(128),
    trace_context VARCHAR,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    CHECK ((status IN ('GRADED', 'FAILED')) = (result IS NOT NULL AND completed_at IS NOT NULL)),
    CHECK (status <> 'PROCESSING' OR claimed_at IS NOT NULL)
);

CREATE INDEX idx_speaking_gradings_due ON speaking_gradings (next_attempt_at, created_at) WHERE status = 'PENDING';
CREATE INDEX idx_speaking_gradings_claimed ON speaking_gradings (claimed_at) WHERE status = 'PROCESSING';
CREATE INDEX idx_speaking_gradings_completed ON speaking_gradings (completed_at) WHERE completed_at IS NOT NULL;
CREATE INDEX idx_speaking_gradings_user ON speaking_gradings (user_id);

-- The transcript and pronunciation scores of a recording, kept only until its grading ends: another attempt does not pay
-- for the same analysis again. position is the place of the recording in the request.
CREATE TABLE speaking_analyses (
    request_id UUID NOT NULL REFERENCES speaking_gradings (request_id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    analysis JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (request_id, position)
);
