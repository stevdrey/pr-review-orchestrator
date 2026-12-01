-- A durable one-shot permit, shared by repeats of the same provider and GitHub revision.
-- Never expire an unknown attempt or retain finding text and source code in this table.
CREATE TABLE finding_publications (
    request_id uuid PRIMARY KEY REFERENCES review_requests (id),
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    pr_number integer NOT NULL CHECK (pr_number > 0),
    base_sha text NOT NULL CHECK (base_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    head_sha text NOT NULL CHECK (head_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    provider text NOT NULL CHECK (provider ~ '^[a-z0-9_-]{1,32}$'),
    status text NOT NULL DEFAULT 'ATTEMPTED'
        CHECK (status IN ('ATTEMPTED', 'PUBLISHED', 'HEAD_UNCONFIRMED', 'BASE_UNCONFIRMED')),
    review_id bigint CHECK (review_id > 0),
    attempted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (installation_id, repository_id, pr_number, base_sha, head_sha, provider),
    CHECK ((status = 'ATTEMPTED') = (review_id IS NULL))
);
