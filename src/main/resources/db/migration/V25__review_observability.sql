-- Ingress allocates one correlation UUID per original authorized delivery. Internal wake-ups
-- inherit it but have no event_action. Keep existing correlation and command keys intact.
CREATE UNIQUE INDEX inbox_github_correlation_idx ON inbox_events (correlation_id)
    WHERE event_action IS NOT NULL;
CREATE INDEX inbox_github_received_idx ON inbox_events (received_at) WHERE event_action IS NOT NULL;
CREATE INDEX inbox_open_review_assessment_idx ON inbox_events (installation_id, repository_id, pr_number, head_sha)
    WHERE event_type = 'sandbox_review_assessment' AND status IN ('PENDING', 'PROCESSING');

-- Optional facts from the signed pull_request payload. Earlier deliveries retain action-only evidence.
ALTER TABLE inbox_events
    ADD COLUMN pr_draft boolean,
    ADD COLUMN pr_updated_at timestamptz,
    ADD CHECK ((pr_draft IS NULL AND pr_updated_at IS NULL)
        OR (event_type = 'pull_request' AND event_action IS NOT NULL AND pr_number IS NOT NULL));
CREATE INDEX inbox_pr_lifecycle_idx ON inbox_events (installation_id, repository_id, pr_number,
    (COALESCE(pr_updated_at, received_at)) DESC, received_at DESC, id DESC)
    WHERE event_type = 'pull_request'
        AND event_action IN ('opened', 'closed', 'reopened', 'ready_for_review', 'converted_to_draft');

ALTER TABLE review_requests
    ADD COLUMN request_trigger text CHECK (request_trigger IN
        ('PR_OPENED', 'PR_READY', 'PR_SYNCHRONIZE', 'PR_REOPENED', 'SANDBOX_OPERATOR', 'PLANNED_REREVIEW', 'COMMENT', 'REVIEW')),
    ADD COLUMN source_delivery_id uuid REFERENCES inbox_events (id),
    ADD CHECK (source_delivery_id IS NULL OR (planned_command_id IS NULL AND request_trigger IS NOT NULL
        AND request_trigger IN ('PR_OPENED', 'PR_READY', 'PR_SYNCHRONIZE', 'PR_REOPENED')));
CREATE INDEX review_requests_source_delivery_idx ON review_requests (source_delivery_id) WHERE source_delivery_id IS NOT NULL;

-- Existing dead deliveries have no reliable terminal timestamp.
ALTER TABLE pr_event_deliveries ADD COLUMN dead_lettered_at timestamptz
    CHECK (dead_lettered_at IS NULL OR status = 'DEAD');

ALTER TABLE queue_transitions DROP CONSTRAINT queue_transitions_error_code_check;
ALTER TABLE queue_transitions ADD CONSTRAINT queue_transitions_error_code_check CHECK (error_code IN (
    'INTERNAL_ERROR', 'AUTHORIZATION_DENIED', 'AUTHORIZATION_UNAVAILABLE', 'INVALID_EVENT', 'UNSUPPORTED_COMMAND',
    'REMOTE_UNAVAILABLE', 'REMOTE_UNCERTAIN', 'LEASE_EXHAUSTED', 'POLICY_DENIED', 'BUDGET_EXHAUSTED'));

CREATE TABLE provider_budget_denials (
    invocation_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    budget_day date NOT NULL CHECK (budget_day = (denied_at AT TIME ZONE 'UTC')::date),
    reason text NOT NULL CHECK (reason IN ('GLOBAL_LIMIT', 'INSTALLATION_LIMIT', 'REPOSITORY_LIMIT',
        'PR_LIMIT', 'ACCOUNTING_HOLD')),
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    pr_number integer NOT NULL CHECK (pr_number > 0),
    head_sha text NOT NULL CHECK (head_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    denied_at timestamptz NOT NULL,
    PRIMARY KEY (budget_day, invocation_id, ordinal, reason),
    FOREIGN KEY (installation_id, repository_id) REFERENCES installation_repositories (installation_id, repository_id)
);
CREATE INDEX provider_budget_denials_scope_idx ON provider_budget_denials (installation_id, repository_id);

-- Operator views project explicit metadata columns. Never add bodies, reference strings,
-- callback URLs, credentials, free-form reasons or raw provider diagnostics to these views.
CREATE VIEW operator_github_deliveries AS
    SELECT id AS inbox_id, delivery_id, correlation_id, installation_id, repository_id, pr_number,
        head_sha, event_type, event_action, received_at, status, attempts, processed_at,
        EXTRACT(EPOCH FROM processed_at - received_at) * 1000 AS processing_ms
    FROM inbox_events
    WHERE event_action IS NOT NULL AND delivery_id ~* '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$';

CREATE VIEW operator_review_actions AS
    SELECT o.id AS command_id, r.id AS request_id, o.review_cycle_id AS cycle_id,
        o.correlation_id, d.delivery_id, d.head_sha AS delivery_head_sha,
        o.installation_id, o.repository_id, c.pr_number, o.expected_head_sha AS head_sha,
        CASE WHEN c.stage IN ('BASELINE', 'DEEP') THEN c.stage END AS stage,
        CASE WHEN o.target_provider ~ '^[A-Za-z0-9_-]{1,64}$' THEN o.target_provider END AS provider,
        r.request_trigger, r.iteration AS request_round,
        o.repository_policy_version AS policy_version, o.status AS command_status,
        r.state AS request_state, r.comment_id, o.created_at, o.completed_at
    FROM outbox_commands o
    JOIN review_cycles c ON c.id = o.review_cycle_id
    LEFT JOIN review_requests r ON r.planned_command_id = o.id
        AND (r.installation_id, r.repository_id, r.pr_number, r.head_sha, r.provider, r.stage)
            = (o.installation_id, o.repository_id, c.pr_number, o.expected_head_sha, o.target_provider, c.stage)
    LEFT JOIN operator_github_deliveries d
        ON (d.correlation_id, d.installation_id, d.repository_id) = (o.correlation_id, o.installation_id, o.repository_id)
    WHERE o.command_type = 'REQUEST_REVIEW'
    UNION ALL
    SELECT NULL, r.id, NULL, d.correlation_id, d.delivery_id, d.head_sha,
        r.installation_id, r.repository_id, r.pr_number, r.head_sha,
        CASE WHEN r.stage IN ('BASELINE', 'DEEP') THEN r.stage END,
        r.provider, r.request_trigger, r.iteration, r.repository_policy_version,
        NULL, r.state, r.comment_id, r.created_at, r.completed_at
    FROM review_requests r
    LEFT JOIN operator_github_deliveries d ON d.inbox_id = r.source_delivery_id
        AND (d.installation_id, d.repository_id, d.pr_number, d.head_sha)
            = (r.installation_id, r.repository_id, r.pr_number, r.head_sha)
    WHERE r.planned_command_id IS NULL;

CREATE VIEW operator_review_attempts AS
    SELECT a.command_id, a.request_id, a.cycle_id, a.correlation_id, a.delivery_id, a.installation_id,
        a.repository_id, a.pr_number, a.head_sha, a.stage, a.provider, a.policy_version,
        q.attempt, q.outcome, q.error_code, q.occurred_at
    FROM operator_review_actions a JOIN queue_transitions q
        ON q.queue = 'OUTBOX' AND q.work_id = a.command_id AND q.correlation_id = a.correlation_id;

CREATE VIEW operator_finding_counts AS
    SELECT c.id AS cycle_id, c.installation_id, c.repository_id, c.pr_number, c.head_sha,
        CASE WHEN c.stage IN ('BASELINE', 'DEEP') THEN c.stage END AS stage,
        CASE WHEN c.review_provider ~ '^[A-Za-z0-9_-]{1,64}$' THEN c.review_provider END AS provider,
        f.source_kind, f.severity, f.status, count(*) AS findings
    FROM findings f JOIN review_cycles c ON c.id = f.review_cycle_id
    GROUP BY c.id, f.source_kind, f.severity, f.status;

CREATE VIEW operator_review_transitions AS
    SELECT installation_id, repository_id, pr_number, transition_id, resulting_head_sha AS head_sha,
        resulting_version, action, resulting_state, ci_status, occurred_at
    FROM pr_review_transitions;

CREATE VIEW operator_provider_usage AS
    SELECT budget_day, installation_id, repository_id, pr_number, provider, model,
        count(*) AS attempts,
        count(*) FILTER (WHERE outcome IS NULL OR outcome = 'UNKNOWN') AS unresolved_attempts,
        count(*) FILTER (WHERE outcome IN ('SUCCEEDED', 'FAILED')) AS measured_attempts,
        sum(input_tokens) FILTER (WHERE outcome IN ('SUCCEEDED', 'FAILED')) AS measured_input_tokens,
        sum(output_tokens) FILTER (WHERE outcome IN ('SUCCEEDED', 'FAILED')) AS measured_output_tokens,
        sum(usd_micros) FILTER (WHERE outcome IN ('SUCCEEDED', 'FAILED')) AS measured_usd_micros,
        sum(charged_tokens) AS charged_tokens,
        sum(charged_usd_micros) AS charged_usd_micros
    FROM provider_usage_attempts
    GROUP BY budget_day, installation_id, repository_id, pr_number, provider, model;

CREATE VIEW operator_provider_reports AS
    SELECT a.invocation_id, a.ordinal, a.installation_id, a.repository_id, a.pr_number, a.head_sha,
        a.provider, a.model, r.report_sequence, r.recorded_at, r.outcome, r.reason,
        r.input_tokens, r.output_tokens, r.usd_micros, r.exceeds_bound, r.reconciliation_conflict
    FROM provider_usage_reports r JOIN provider_usage_attempts a USING (invocation_id, ordinal);

CREATE VIEW operator_provider_denials AS
    SELECT invocation_id, ordinal, budget_day, reason, installation_id, repository_id, pr_number, head_sha, denied_at
    FROM provider_budget_denials;

-- Alert on the current visit, with grace for remote reviews, bounded retries and operator holds.
-- A fresh command, a scheduled quiet period or an unexpired lease is not orphaned work.
CREATE VIEW operator_orphaned_reviews AS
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

CREATE VIEW operator_review_alerts AS
    WITH dead_queue_work AS (
        SELECT 'INBOX'::text AS queue, id AS work_id, 'inbox:' || id AS alert_key, installation_id,
            repository_id, pr_number, head_sha, correlation_id, processed_at AS since
        FROM inbox_events WHERE status = 'DEAD'
        UNION ALL
        SELECT 'OUTBOX', o.id, 'command:' || o.id, o.installation_id, o.repository_id, c.pr_number,
            o.expected_head_sha, o.correlation_id, o.completed_at
        FROM outbox_commands o JOIN review_cycles c ON c.id = o.review_cycle_id WHERE o.status = 'DEAD'
    )
    SELECT 'POISON_EVENT'::text AS alert, w.alert_key, w.installation_id, w.repository_id, w.pr_number,
        w.head_sha, w.correlation_id, w.since, COALESCE(j.error_code, 'DEAD') AS reason
    FROM dead_queue_work w
    LEFT JOIN LATERAL (
        SELECT q.error_code FROM queue_transitions q
        WHERE q.queue = w.queue AND q.work_id = w.work_id AND q.correlation_id = w.correlation_id
            AND q.outcome = 'DEAD'
        ORDER BY q.occurred_at DESC, q.id DESC
        LIMIT 1
    ) j ON true
    UNION ALL
    SELECT 'POISON_EVENT', 'subscription:' || d.subscription_id || '/' || d.event_id, e.installation_id,
        e.repository_id, e.pr_number, t.resulting_head_sha, NULL, d.dead_lettered_at, d.last_outcome
    FROM pr_event_deliveries d JOIN pr_domain_events e ON e.id = d.event_id
    JOIN pr_review_transitions t USING (installation_id, repository_id, pr_number, transition_id)
    WHERE d.status = 'DEAD'
    UNION ALL
    SELECT 'BUDGET_EXHAUSTED', 'metered:' || budget_day || '/' || invocation_id || '/' || ordinal || '/' || reason,
        installation_id, repository_id, pr_number, head_sha, NULL, denied_at, reason
    FROM operator_provider_denials
    WHERE budget_day = (statement_timestamp() AT TIME ZONE 'UTC')::date AND reason <> 'ACCOUNTING_HOLD'
    UNION ALL
    SELECT 'BUDGET_EXHAUSTED', 'sandbox:' || a.command_id, a.installation_id, a.repository_id, a.pr_number,
        a.head_sha, a.correlation_id, a.completed_at, 'SANDBOX_LIMIT'
    FROM operator_review_actions a JOIN outbox_commands o ON o.id = a.command_id
    WHERE o.status = 'CANCELLED' AND o.last_error_code = 'BUDGET_EXHAUSTED'
    UNION ALL
    SELECT 'ACCOUNTING_HOLD', 'report:' || r.report_sequence, r.installation_id, r.repository_id, r.pr_number,
        r.head_sha, NULL, r.recorded_at, 'VERIFIED_BOUND_EXCEEDED'
    FROM operator_provider_reports r CROSS JOIN provider_budget_policy p
    WHERE p.singleton AND r.exceeds_bound AND r.report_sequence > p.cleared_through_report
    UNION ALL
    SELECT 'ORPHANED_REVIEW', 'pr:' || installation_id || '/' || repository_id || '/' || pr_number || '/' || head_sha
        || '/' || head_epoch || '/' || CASE WHEN state = 'DEEP_REVIEW' THEN 'DEEP' ELSE 'BASELINE' END,
        installation_id, repository_id, pr_number, head_sha, NULL, waiting_since, state
    FROM operator_orphaned_reviews;

REVOKE ALL ON operator_github_deliveries, operator_review_actions, operator_review_attempts,
    operator_finding_counts, operator_review_transitions, operator_provider_usage, operator_provider_reports,
    operator_provider_denials, operator_orphaned_reviews, operator_review_alerts, provider_budget_denials FROM PUBLIC;
