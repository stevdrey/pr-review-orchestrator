CREATE TABLE fix_worker_operators (
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    database_role name NOT NULL,
    operator_id bigint NOT NULL CHECK (operator_id > 0),
    PRIMARY KEY (installation_id, repository_id, database_role),
    FOREIGN KEY (installation_id, repository_id)
        REFERENCES installation_repositories (installation_id, repository_id)
);

CREATE TABLE fix_worker_attempts (
    attempt_id uuid PRIMARY KEY,
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    pr_number integer NOT NULL,
    head_sha text NOT NULL CHECK (head_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    operator_id bigint NOT NULL CHECK (operator_id > 0),
    archive_sha256 text NOT NULL CHECK (archive_sha256 ~ '^[0-9a-f]{64}$'),
    image_id text NOT NULL CHECK (image_id ~ '^sha256:[0-9a-f]{64}$'),
    status text NOT NULL DEFAULT 'RUNNING' CHECK (status IN (
        'RUNNING', 'DISABLED', 'NO_PATCH', 'PROPOSED', 'STALE', 'TIMED_OUT',
        'OUTPUT_LIMIT', 'WORKER_FAILED', 'CLEANUP_REQUIRED', 'RECOVERED')),
    patch_sha256 text CHECK (patch_sha256 ~ '^[0-9a-f]{64}$'),
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    UNIQUE (installation_id, repository_id, pr_number, head_sha),
    FOREIGN KEY (installation_id, repository_id, pr_number)
        REFERENCES pr_review_states (installation_id, repository_id, pr_number),
    CHECK ((status = 'RUNNING') = (finished_at IS NULL)),
    CHECK ((status = 'PROPOSED') = (patch_sha256 IS NOT NULL))
);

-- One reserved slot across processes. Uncertain cleanup is deliberately not a lease.
CREATE UNIQUE INDEX fix_worker_single_active_attempt ON fix_worker_attempts ((true))
    WHERE status IN ('RUNNING', 'CLEANUP_REQUIRED');
