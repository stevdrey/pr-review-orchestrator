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

-- An inline decision covers one source revision and one visit to the head. Unchanged re-reads keep it.
-- Keep the underlying evidence and the independent verifier's status intact.
CREATE VIEW owner_inline_dispositions AS
SELECT DISTINCT ON (f.id) f.id,
    CASE a.action WHEN 'DISMISS' THEN 'DISMISSED' ELSE 'ACKNOWLEDGED' END AS status
FROM findings f JOIN owner_actions a ON a.target_id = f.stable_finding_id
    AND (a.installation_id, a.repository_id, a.pr_number) = (f.installation_id, f.repository_id, f.pr_number)
JOIN pr_review_states p ON (p.installation_id, p.repository_id, p.pr_number) =
    (a.installation_id, a.repository_id, a.pr_number)
JOIN review_evidence_sources decided ON (decided.snapshot_id, decided.source_id) = (a.snapshot_id, f.source_id)
JOIN review_evidence_sources latest ON (latest.snapshot_id, latest.source_id) = (f.evidence_snapshot_id, f.source_id)
    AND latest.body_sha256 = decided.body_sha256 AND latest.feedback = decided.feedback
    AND latest.source_updated_at IS NOT DISTINCT FROM decided.source_updated_at
WHERE f.source_kind = 'REVIEW_COMMENT' AND f.status IN ('OPEN', 'ACKNOWLEDGED')
    AND a.outcome = 'APPLIED' AND a.action IN ('ACKNOWLEDGE', 'DISMISS')
    AND p.head_sha = a.head_sha AND NOT EXISTS (
        SELECT 1 FROM pr_review_transitions t WHERE (t.installation_id, t.repository_id, t.pr_number) =
            (a.installation_id, a.repository_id, a.pr_number)
            AND t.action IN ('UPDATE_HEAD', 'CONFIRM_HEAD') AND t.resulting_version > a.head_version)
ORDER BY f.id, a.action_order DESC;

REVOKE ALL ON owner_grants, owner_actions, owner_review_switches, owner_inline_dispositions FROM PUBLIC;

-- V34 plus the owner stop. Fix and CI repair attempts share this check.
CREATE OR REPLACE FUNCTION fix_worker_target_current(
    p_installation bigint, p_repository bigint, p_pr integer, p_head text, p_operator bigint
) RETURNS boolean LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT "${flyway:defaultSchema}".fix_worker_operator_allowed(p_installation, p_repository, p_operator) THEN
        RETURN false;
    END IF;
    PERFORM pg_advisory_xact_lock_shared(hashtextextended(
        'review-policy:' || p_installation || ':' || p_repository, 0));
    IF coalesce((
        SELECT v.held FROM "${flyway:defaultSchema}".repository_review_policy_versions v
        WHERE (v.installation_id, v.repository_id) = (p_installation, p_repository)
        ORDER BY v.version DESC LIMIT 1
    ), false) THEN
        RETURN false;
    END IF;
    IF EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".owner_review_switches o
        WHERE (o.installation_id, o.repository_id) = (p_installation, p_repository) AND o.stopped
    ) THEN
        RETURN false;
    END IF;
    RETURN EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".pr_review_states p
        WHERE (p.installation_id, p.repository_id, p.pr_number) = (p_installation, p_repository, p_pr)
            AND p.head_sha = p_head AND p.state <> 'PAUSED'
        FOR SHARE OF p
    );
END;
$$;

-- V25 plus the owner stop. A deliberate stop is not orphaned work.
CREATE OR REPLACE VIEW operator_orphaned_reviews AS
    SELECT s.installation_id, s.repository_id, s.pr_number, s.head_sha, visit.epoch AS head_epoch, s.state,
        COALESCE(t.occurred_at, s.created_at) AS waiting_since
    FROM pr_review_states s
    JOIN installations i USING (installation_id)
    JOIN installation_repositories m USING (installation_id, repository_id)
    JOIN LATERAL (
        SELECT held, stages, providers, iteration_cap FROM repository_review_policy_versions p
        WHERE (p.installation_id, p.repository_id) = (s.installation_id, s.repository_id)
        ORDER BY version DESC LIMIT 1
    ) p ON true
    LEFT JOIN LATERAL (
        -- Lifecycle applies to the PR across head changes. Use accepted deliveries even if dispatch has not run.
        SELECT CASE
            WHEN e.event_action IN ('closed', 'converted_to_draft') THEN false
            WHEN e.event_action = 'ready_for_review' THEN true
            ELSE NOT COALESCE(e.pr_draft, false)
        END AS reviewable
        FROM inbox_events e
        WHERE (e.installation_id, e.repository_id, e.pr_number) = (s.installation_id, s.repository_id, s.pr_number)
            AND e.event_type = 'pull_request'
            AND e.event_action IN ('opened', 'closed', 'reopened', 'ready_for_review', 'converted_to_draft')
        ORDER BY COALESCE(e.pr_updated_at, e.received_at) DESC, e.received_at DESC, e.id DESC
        LIMIT 1
    ) lifecycle ON true
    LEFT JOIN LATERAL (
        SELECT occurred_at FROM pr_review_transitions t
        WHERE (t.installation_id, t.repository_id, t.pr_number) = (s.installation_id, s.repository_id, s.pr_number)
            AND t.action IN ('MARK_READY', 'START_REVIEW', 'BASELINE_CLEAN', 'UPDATE_HEAD', 'CONFIRM_HEAD', 'RESUME')
        ORDER BY resulting_version DESC LIMIT 1
    ) t ON true
    CROSS JOIN LATERAL (
        -- Same visit rule as JdbcFixCorrelationStore.headEpoch. The first arrival has epoch zero.
        SELECT greatest(0, max(resulting_version) FILTER (WHERE action = 'CONFIRM_HEAD' AND resulting_head_sha = s.head_sha),
            CASE WHEN max(resulting_version) FILTER (WHERE action = 'UPDATE_HEAD' AND resulting_head_sha = s.head_sha)
                    > min(resulting_version) FILTER (WHERE action = 'UPDATE_HEAD' AND expected_head_sha = s.head_sha)
                THEN max(resulting_version) FILTER (WHERE action = 'UPDATE_HEAD' AND resulting_head_sha = s.head_sha)
            END) AS epoch
        FROM pr_review_transitions v
        WHERE (v.installation_id, v.repository_id, v.pr_number) = (s.installation_id, s.repository_id, s.pr_number)
            AND v.action IN ('UPDATE_HEAD', 'CONFIRM_HEAD')
    ) visit
    CROSS JOIN LATERAL (
        SELECT CASE WHEN s.state = 'DEEP_REVIEW' THEN 'DEEP' ELSE 'BASELINE' END AS stage
    ) target
    CROSS JOIN LATERAL (
        SELECT COALESCE(max(r.iteration), 0) AS used,
            COALESCE(bool_or(w.current_work), false) AS has_current_work,
            COALESCE(bool_or(w.current_work AND COALESCE(r.completed_at, r.created_at)
                > statement_timestamp() - interval '1 hour'), false) AS has_recent_work
        FROM review_requests r
        CROSS JOIN LATERAL (
            SELECT r.head_sha = s.head_sha AND r.head_epoch = visit.epoch
                AND r.stage = target.stage AND r.state <> 'NOT_SENT' AS current_work
        ) w
        WHERE (r.installation_id, r.repository_id, r.pr_number) = (s.installation_id, s.repository_id, s.pr_number)
    ) requests
    CROSS JOIN LATERAL (
        -- Mirror JdbcRepositoryPolicy.occupied: count uncancelled commands only while no
        -- retained reservation for their target already occupies a slot.
        SELECT count(*) FILTER (WHERE o.status <> 'CANCELLED' AND NOT EXISTS (
                SELECT 1 FROM review_requests r
                WHERE (r.installation_id, r.repository_id, r.pr_number, r.head_sha, r.stage, r.provider)
                    = (c.installation_id, c.repository_id, c.pr_number, o.expected_head_sha, c.stage, o.target_provider)
            )) AS unreserved,
            COALESCE(bool_or(w.current_work), false) AS has_current_work,
            COALESCE(bool_or(w.current_work AND (
                    (o.status = 'PENDING' AND o.attempts < o.max_attempts
                        AND o.available_at > statement_timestamp() - interval '1 hour')
                    OR (o.status = 'PROCESSING' AND o.locked_until > statement_timestamp())
                    OR (o.status = 'SUCCEEDED' AND o.completed_at > statement_timestamp() - interval '1 hour')
                )), false) AS has_recent_work
        FROM outbox_commands o JOIN review_cycles c ON c.id = o.review_cycle_id
        CROSS JOIN LATERAL (
            SELECT o.expected_head_sha = s.head_sha AND c.stage = target.stage
                AND (o.planned_head_epoch IS NULL OR o.planned_head_epoch = visit.epoch)
                AND o.status IN ('PENDING', 'PROCESSING', 'SUCCEEDED') AS current_work
        ) w
        WHERE (c.installation_id, c.repository_id, c.pr_number) = (s.installation_id, s.repository_id, s.pr_number)
            AND o.command_type = 'REQUEST_REVIEW'
    ) commands
    WHERE i.status = 'ACTIVE' AND m.enabled AND NOT p.held
        AND NOT EXISTS (SELECT 1 FROM owner_review_switches o WHERE o.stopped
            AND (o.installation_id, o.repository_id) = (s.installation_id, s.repository_id))
        AND cardinality(p.providers) > 0
        AND target.stage = ANY (p.stages)
        AND COALESCE(lifecycle.reviewable, true)
        AND (s.state IN ('WAITING_FOR_REVIEW', 'REVIEWING') OR (s.state = 'DEEP_REVIEW' AND s.deep_clean_sha IS NULL))
        AND COALESCE(t.occurred_at, s.created_at) <= statement_timestamp() - interval '1 hour'
        AND NOT requests.has_recent_work AND NOT commands.has_recent_work
        -- A full cap blocks new work. An overdue current-stage request or command owns a slot.
        AND (requests.has_current_work OR commands.has_current_work OR requests.used < p.iteration_cap - commands.unreserved)
        AND NOT EXISTS (
            SELECT 1 FROM inbox_events e
            WHERE (e.installation_id, e.repository_id, e.pr_number, e.head_sha)
                = (s.installation_id, s.repository_id, s.pr_number, s.head_sha)
                AND e.event_type = 'sandbox_review_assessment'
                AND e.status IN ('PENDING', 'PROCESSING')
                AND ((e.status = 'PENDING' AND e.attempts < e.max_attempts
                        AND e.available_at > statement_timestamp() - interval '1 hour')
                    OR (e.status = 'PROCESSING' AND e.locked_until > statement_timestamp()))
        );
