-- Provisioned independently of dashboard viewers, MCP sessions and policy operators.
CREATE TABLE owner_grants (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    token_sha256 text NOT NULL UNIQUE CHECK (token_sha256 ~ '^[0-9a-f]{64}$'),
    actor_id bigint NOT NULL CHECK (actor_id > 0),
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    owner_role text NOT NULL DEFAULT 'OWNER' CHECK (owner_role = 'OWNER'),
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    FOREIGN KEY (installation_id, repository_id)
        REFERENCES installation_repositories (installation_id, repository_id),
    UNIQUE (id, actor_id, installation_id, repository_id),
    CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '15 minutes')
);

-- The append-only journal is also the source of approval and emergency stop state.
CREATE TABLE owner_actions (
    command_id uuid PRIMARY KEY,
    action_order bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    grant_id uuid NOT NULL,
    actor_id bigint NOT NULL,
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    pr_number integer NOT NULL,
    head_sha text NOT NULL CHECK (head_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    head_version bigint NOT NULL CHECK (head_version >= 0),
    action text NOT NULL CHECK (action IN ('PAUSE', 'APPROVE_RESUME', 'CANCEL_APPROVAL', 'RESUME',
        'ACKNOWLEDGE', 'DISMISS', 'STOP_REVIEWS', 'RESTORE_REVIEWS')),
    reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 240 AND reason !~ '[[:cntrl:]]'),
    target_id uuid,
    snapshot_id uuid,
    outcome text NOT NULL CHECK (outcome IN ('APPLIED', 'STALE_HEAD', 'STALE_VERSION',
        'STALE_TARGET', 'GUARD_REJECTED', 'HEAD_UNAVAILABLE')),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approval_until timestamptz,
    FOREIGN KEY (grant_id, actor_id, installation_id, repository_id)
        REFERENCES owner_grants (id, actor_id, installation_id, repository_id),
    FOREIGN KEY (installation_id, repository_id, pr_number)
        REFERENCES pr_review_states (installation_id, repository_id, pr_number),
    CHECK ((action IN ('ACKNOWLEDGE', 'DISMISS')) = (snapshot_id IS NOT NULL)),
    CHECK (action IN ('PAUSE', 'APPROVE_RESUME', 'STOP_REVIEWS') OR target_id IS NOT NULL),
    CHECK ((action = 'APPROVE_RESUME' AND outcome = 'APPLIED') = (approval_until IS NOT NULL)),
    CHECK (approval_until > occurred_at AND approval_until <= occurred_at + interval '5 minutes')
);
CREATE INDEX owner_actions_pr ON owner_actions (installation_id, repository_id, pr_number, action_order DESC);
CREATE INDEX owner_actions_switch ON owner_actions (installation_id, repository_id, action_order DESC)
    WHERE outcome = 'APPLIED' AND action IN ('STOP_REVIEWS', 'RESTORE_REVIEWS');
CREATE INDEX owner_actions_target ON owner_actions (target_id, action_order DESC) WHERE outcome = 'APPLIED';
CREATE UNIQUE INDEX owner_approval_use ON owner_actions (target_id)
    WHERE outcome = 'APPLIED' AND action IN ('RESUME', 'CANCEL_APPROVAL');

-- Workers need the additional hold even when the HTTP route has since been disabled.
CREATE VIEW owner_review_switches AS
SELECT DISTINCT ON (installation_id, repository_id)
    installation_id, repository_id, command_id, action_order, action = 'STOP_REVIEWS' AS stopped
FROM owner_actions WHERE outcome = 'APPLIED' AND action IN ('STOP_REVIEWS', 'RESTORE_REVIEWS')
ORDER BY installation_id, repository_id, action_order DESC;

-- An inline decision covers one normalized occurrence and one visit to the head.
-- Keep the underlying evidence and the independent verifier's status intact.
CREATE VIEW owner_inline_dispositions AS
SELECT DISTINCT ON (f.id) f.id,
    CASE a.action WHEN 'DISMISS' THEN 'DISMISSED' ELSE 'ACKNOWLEDGED' END AS status
FROM findings f JOIN owner_actions a ON a.target_id = f.stable_finding_id
    AND a.snapshot_id = f.evidence_snapshot_id
    AND (a.installation_id, a.repository_id, a.pr_number) = (f.installation_id, f.repository_id, f.pr_number)
JOIN pr_review_states p ON (p.installation_id, p.repository_id, p.pr_number) =
    (a.installation_id, a.repository_id, a.pr_number)
WHERE f.source_kind = 'REVIEW_COMMENT' AND f.status IN ('OPEN', 'ACKNOWLEDGED')
    AND a.outcome = 'APPLIED' AND a.action IN ('ACKNOWLEDGE', 'DISMISS')
    AND p.head_sha = a.head_sha AND NOT EXISTS (
        SELECT 1 FROM pr_review_transitions t WHERE (t.installation_id, t.repository_id, t.pr_number) =
            (a.installation_id, a.repository_id, a.pr_number)
            AND t.action IN ('UPDATE_HEAD', 'CONFIRM_HEAD') AND t.resulting_version > a.head_version)
ORDER BY f.id, a.action_order DESC;

REVOKE ALL ON owner_grants, owner_actions, owner_review_switches, owner_inline_dispositions FROM PUBLIC;
