\set ON_ERROR_STOP on
\pset pager off
BEGIN READ ONLY;

\echo 'GitHub delivery processing | Last 24 hours'
SELECT event_type, status, count(*) AS deliveries,
    round(percentile_cont(0.95) WITHIN GROUP (ORDER BY processing_ms)::numeric, 1) AS p95_processing_ms
FROM operator_github_deliveries
WHERE received_at >= now() - interval '24 hours'
GROUP BY event_type, status
ORDER BY event_type, status;

\echo 'Review actions | Last 24 hours'
SELECT provider, stage, command_status, request_state, count(*) AS actions,
    count(request_id) AS request_rounds, count(comment_id) AS comment_receipts
FROM operator_review_actions
WHERE created_at >= now() - interval '24 hours'
GROUP BY provider, stage, command_status, request_state
ORDER BY provider, stage, command_status, request_state;

\echo 'Findings | Retained occurrences across review cycles'
SELECT source_kind, severity, status, sum(findings) AS occurrences
FROM operator_finding_counts
GROUP BY source_kind, severity, status
ORDER BY source_kind, severity, status;

\echo 'Review decisions | Last 24 hours'
SELECT action, resulting_state, count(*) AS transitions
FROM operator_review_transitions
WHERE occurred_at >= now() - interval '24 hours'
GROUP BY action, resulting_state
ORDER BY action, resulting_state;

\echo 'Dispatch errors | Last 24 hours'
SELECT provider, error_code, count(*) AS attempts
FROM operator_review_attempts
WHERE occurred_at >= now() - interval '24 hours' AND error_code IS NOT NULL
GROUP BY provider, error_code
ORDER BY provider, error_code;

\echo 'Provider reports | Last 24 hours'
SELECT provider, model, outcome, reason, count(*) AS reports
FROM operator_provider_reports
WHERE recorded_at >= now() - interval '24 hours'
GROUP BY provider, model, outcome, reason
ORDER BY provider, model, outcome, reason;

\echo 'Usage | Today in UTC'
SELECT provider, model, sum(attempts) AS attempts, sum(unresolved_attempts) AS unresolved_attempts,
    sum(measured_attempts) AS measured_attempts, sum(measured_usd_micros) / 1000000 AS measured_usd,
    sum(charged_usd_micros) / 1000000 AS budget_charged_usd
FROM operator_provider_usage
WHERE budget_day = (now() AT TIME ZONE 'UTC')::date
GROUP BY provider, model
ORDER BY provider, model;

\echo 'Operator alerts'
SELECT alert, count(*) AS alerts, min(since) AS oldest
FROM operator_review_alerts
GROUP BY alert
ORDER BY alert;

\echo 'Recent operator alerts | Latest 50'
SELECT alert, alert_key, installation_id, repository_id, pr_number, head_sha, correlation_id, since, reason
FROM operator_review_alerts
ORDER BY since DESC NULLS LAST, alert_key
LIMIT 50;

COMMIT;
