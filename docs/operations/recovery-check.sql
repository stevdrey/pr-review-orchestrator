-- V38. Run as the trusted database owner on a quiescent source and its isolated restore.
-- Compare private aggregate evidence without exporting rows, credentials or operator text.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL row_security = off;
SET LOCAL DateStyle = 'ISO, YMD';

SELECT installed_rank, version, checksum, success
FROM flyway_schema_history ORDER BY installed_rank;

SELECT * FROM (VALUES
    ('installations',           (SELECT count(*) FROM installations)),
    ('active_installations',    (SELECT count(*) FROM installations WHERE status = 'ACTIVE')),
    ('suspended_installations', (SELECT count(*) FROM installations WHERE status = 'SUSPENDED')),
    ('revoked_installations',   (SELECT count(*) FROM installations WHERE status = 'REVOKED')),
    ('enabled_repositories',    (SELECT count(*) FROM installation_repositories WHERE enabled)),
    ('policy_versions',         (SELECT count(*) FROM repository_review_policy_versions)),
    ('held_repositories',       (SELECT count(*) FROM (
                                     SELECT DISTINCT ON (installation_id, repository_id) held
                                     FROM repository_review_policy_versions
                                     ORDER BY installation_id, repository_id, version DESC
                                 ) latest WHERE held)),
    ('owner_actions',           (SELECT count(*) FROM owner_actions)),
    ('owner_stops',             (SELECT count(*) FROM owner_review_switches WHERE stopped)),
    ('unrevoked_owners',        (SELECT count(*) FROM owner_grants WHERE revoked_at IS NULL)),
    ('unrevoked_viewers',       (SELECT count(*) FROM dashboard_viewer_grants WHERE revoked_at IS NULL)),
    ('unrevoked_mcp',           (SELECT count(*) FROM mcp_tool_sessions WHERE revoked_at IS NULL)),
    ('unrevoked_subscriptions', (SELECT count(*) FROM pr_event_subscriptions WHERE revoked_at IS NULL)),
    ('pr_states',               (SELECT count(*) FROM pr_review_states)),
    ('transitions',             (SELECT count(*) FROM pr_review_transitions)),
    ('findings',                (SELECT count(*) FROM findings)),
    ('clean_evidence',          (SELECT count(*) FROM review_clean_evidence)),
    ('queue_transitions',       (SELECT count(*) FROM queue_transitions)),
    ('audit_entries',           (SELECT count(*) FROM audit_entries)),
    ('budget_policies',         (SELECT count(*) FROM provider_budget_policy)),
    ('usage_reports',           (SELECT count(*) FROM provider_usage_reports)),
    ('uncleared_overages',      (SELECT count(*) FROM provider_usage_reports r
                                 CROSS JOIN provider_budget_policy p
                                 WHERE r.exceeds_bound AND r.report_sequence > p.cleared_through_report))
) AS counts(metric, total) ORDER BY metric;

SELECT 'inbox' AS work, status, count(*) FROM inbox_events GROUP BY status
UNION ALL SELECT 'outbox', status, count(*) FROM outbox_commands GROUP BY status
UNION ALL SELECT 'reviews', state, count(*) FROM review_requests GROUP BY state
UNION ALL SELECT 'notices', status, count(*) FROM author_notifications GROUP BY status
UNION ALL SELECT 'callbacks', status, count(*) FROM pr_event_deliveries GROUP BY status
UNION ALL SELECT 'publications', status, count(*) FROM finding_publications GROUP BY status
UNION ALL SELECT 'branches', state, count(*) FROM managed_review_branch_operations GROUP BY state
UNION ALL SELECT 'fixes', status, count(*) FROM fix_worker_attempts GROUP BY status
ORDER BY 1, 2;

SELECT budget_day, count(*), sum(charged_tokens), sum(charged_usd_micros),
       count(*) FILTER (WHERE outcome IS NULL OR outcome = 'UNKNOWN') AS unresolved
FROM provider_usage_attempts GROUP BY budget_day ORDER BY budget_day;

-- Sandbox Codex holds use their own units and ledger. Scope and request keys stay private.
SELECT 'sandbox_limits' AS ledger, usage_unit, count(*), sum(capacity) AS capacity, sum(reserved) AS held_units
FROM sandbox_codex_budget_limits GROUP BY usage_unit
UNION ALL SELECT 'sandbox_reservations', usage_unit, count(*), NULL, sum(units)
FROM sandbox_codex_budget_reservations GROUP BY usage_unit
ORDER BY 1, 2;
COMMIT;
