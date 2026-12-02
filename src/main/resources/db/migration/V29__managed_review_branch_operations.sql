CREATE SEQUENCE managed_review_branch_completion_order;

CREATE TABLE managed_review_branch_operations (
    operation_id uuid NOT NULL,
    fence uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('PUBLISH', 'ADVANCE')),
    repository_id bigint NOT NULL CHECK (repository_id > 0),
    branch_name text NOT NULL CHECK (branch_name ~ '^review/[A-Za-z0-9][A-Za-z0-9_-]{0,79}$'),
    expected_head text NOT NULL CHECK (expected_head ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    next_head text CHECK (next_head ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    actor_id bigint CHECK (actor_id > 0),
    state text NOT NULL DEFAULT 'PREPARING' CHECK (state IN ('PREPARING', 'IN_FLIGHT', 'ADVANCED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    completion_order bigint UNIQUE,
    PRIMARY KEY (kind, operation_id),
    CHECK ((kind = 'ADVANCE') = (next_head IS NOT NULL)),
    CHECK ((kind = 'ADVANCE') = (actor_id IS NOT NULL)),
    CHECK (state <> 'ADVANCED' OR kind = 'ADVANCE'),
    CHECK ((state = 'ADVANCED') = (completed_at IS NOT NULL)),
    CHECK ((state = 'ADVANCED') = (completion_order IS NOT NULL)),
    CHECK (expected_head IS DISTINCT FROM next_head)
);

CREATE UNIQUE INDEX managed_review_branch_active_operation
    ON managed_review_branch_operations (repository_id, branch_name)
    WHERE state IN ('PREPARING', 'IN_FLIGHT');

CREATE INDEX managed_review_branch_last_advance
    ON managed_review_branch_operations (repository_id, branch_name, completion_order DESC)
    WHERE state = 'ADVANCED';
