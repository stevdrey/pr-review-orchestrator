# Review observability and operator alerts

[Issue #30](https://github.com/stevdrey/pr-review-orchestrator/issues/30) adds a read-only PostgreSQL dashboard, a durable alert feed and structured log events. The database views apply to the service installation as a whole. Use a private connection and a dedicated operator login for this dashboard.

For browser access limited to specific repositories, use the [private web dashboard](operator-dashboard.md). Keep the deployment-wide SQL observer role separate from browser viewers.

## Open the dashboard

Apply Flyway V25, then provision a read-only group with the database administrator. This example assumes the default `public` schema. Grant group membership to the trusted dashboard or monitoring login out of band. The listed views provide all of its required data access.

```sql
CREATE ROLE pro_review_observer NOLOGIN;
GRANT USAGE ON SCHEMA public TO pro_review_observer;
GRANT SELECT ON public.operator_github_deliveries, public.operator_review_actions,
    public.operator_review_attempts, public.operator_finding_counts, public.operator_review_transitions,
    public.operator_provider_usage, public.operator_provider_reports, public.operator_provider_denials,
    public.operator_review_alerts
    TO pro_review_observer;
```

The application budget writer also needs `INSERT` on `provider_budget_denials` if it runs with explicit grants. Keep runtime and observer credentials separate. Set a statement timeout on the observer login appropriate to the data volume and keep its connection string in the deployment's secret store.

```sh
psql -X service=pr-review-observer -f docs/development/review-observability-dashboard.sql
```

The [dashboard queries](review-observability-dashboard.sql) cover durable GitHub delivery processing time, review rounds and comment receipts, finding occurrences by kind/severity/state, lifecycle decisions and dispatch errors, metered provider/model errors, and account-wide budget usage. Finding totals count retained occurrences, so a stable finding seen in two review cycles can contribute twice. A comment receipt records GitHub accepting a review request. Provider execution and the reviewed SHA require separately authenticated completion evidence.

## Trace a review

Use a webhook response's `X-Correlation-ID` or the GitHub delivery UUID. The original delivery remains the source when a retry or scheduled assessment inherits its correlation. The action's `head_sha` records the SHA the action targeted. The independent `delivery_head_sha` records the webhook's observation when one was present.

```sql
SELECT delivery_id, delivery_head_sha, head_sha, command_id, request_id, cycle_id,
       request_trigger, request_round, policy_version, command_status, request_state, comment_id
FROM operator_review_actions
WHERE correlation_id = '<correlation UUID>';

SELECT command_id, head_sha, attempt, outcome, error_code, occurred_at
FROM operator_review_attempts
WHERE correlation_id = '<correlation UUID>'
ORDER BY occurred_at, attempt;
```

Standard Codex dispatch requires the persisted inbox event ID for the authorized, matching PR trigger and SHA. A planned request inherits the delivery through its outbox command. A terminal-only sandbox operator request has its own durable request ID and pinned SHA because a person initiates it. Historical direct requests without provenance retain empty delivery fields. Follow any resulting state changes in `operator_review_transitions` by PR and SHA.

Direct requests keep a foreign key to the original inbox row. Retain that row with the request evidence when planning inbox retention.

The ingress log event `github_delivery_acknowledged` measures local handler time through committed acceptance and identifies duplicates by the canonical correlation ID. The dashboard's `processing_ms` measures time from the durable receipt timestamp to the terminal inbox state, including queuing and retries. GitHub-to-service network latency is unavailable because ingress has no reliable send timestamp. `review_assessed` records the classifier's verdict and stable reason and can be joined to the dashboard by request UUID. `codex_completion_unavailable` records a failure reading an approved completion source.

## Monitor alerts

Poll the alert feed using the observer login. Configure the deployment's monitor to notify operators on a new `alert_key` and to report query or connection failures separately. The same feed can be watched from an interactive `psql` session using `\watch 60` after the query. Keys are stable across polling and recovery of the same evidence.

```sql
SELECT alert, alert_key, installation_id, repository_id, pr_number, head_sha, correlation_id, since, reason
FROM operator_review_alerts;
```

| Alert | Evidence and operator action |
| --- | --- |
| `POISON_EVENT` | A durable inbox event, outbox command or domain event delivery reached its dead-letter state. Inbox and outbox alerts show the terminal journal's allowlisted error code when available. Earlier rows without terminal journal evidence show `DEAD`. Reconcile any uncertain effects before considering recovery. |
| `BUDGET_EXHAUSTED` | A daily metered reservation was denied by a global, installation, repository or PR cap, or a planned Codex command was cancelled because its sandbox reservation did not fit. Inspect the policy and retained holds. Metered denials deduplicate by UTC day, logical attempt and reason. The isolated one-shot launcher reports its budget denial locally. |
| `ACCOUNTING_HOLD` | A provider report exceeded a verified bound. Inspect the measured report and clear the hold only through the documented accounting procedure. |
| `ORPHANED_REVIEW` | A reviewable PR has waited at least one hour for its current review stage and head without recent evidence of work. The active repository policy must list the stage and at least one provider. A PR waiting for new work also needs a free iteration slot. A stalled request or command for the current stage and head remains visible when the cap is full. Closure, draft status, a scheduled assessment or command, an active lease, a recent completion or request, an operator hold and an [owner stop](owner-controls.md) suppress this signal. |

The latest accepted PR lifecycle observation applies across head changes. Closing a PR or turning it into a draft suppresses the alert. Reopening a non-draft PR or marking it ready makes it eligible for the existing overdue check. Ordering uses the signed PR update time when present, with receipt time as the fallback and tie-breaker. Earlier rows with only an action still contribute lifecycle evidence. This observation affects the alert feed only.

One hour is the initial orphan threshold. A review awaiting remote completion longer than that can trigger the alert. Dead letters and historical sandbox denials stay visible for triage. Subscription alerts use the dead-letter time. Earlier subscription dead letters with unknown timing sort after alerts with known timestamps. Daily quota-denial alerts roll over at UTC midnight and remain queryable in `operator_provider_denials`. Accounting alerts clear through the accounting workflow. Operator notifications require a monitor configured in the deployment.

## Redaction and provider limits

The views select identifiers, status codes, timings and accounting amounts. They exclude webhook and review bodies, source paths, content references, callbacks, credentials, billing-account identifiers, prompts, and arbitrary exception or disposition text. The new log events use local IDs, validated SHAs and enum values. Maintain that boundary when configuring HTTP, database, or provider debug logging. Put only approved provider and model identifiers in metered adapter labels.

Measured USD in the dashboard comes from accepted terminal reports for metered attempts. Budget-charged USD includes protective holds for uncertain usage. For an accounting hold, use its report sequence to inspect the observed `input_tokens`, `output_tokens` and `usd_micros` in `operator_provider_reports`. Missing amounts stay null. A flagged conflicting report shows the provider's observation while accepted charges remain in `operator_provider_usage`. Native Codex financial attribution per review and native authenticated completion remain unverified. GitHub comment receipts and sandbox reservation units yield no supported estimate of Codex spend. The Decisions evaluation is a separate spike. The alert feed is available to a private operator login.

## Verification

The initial implementation passed `./gradlew --offline clean build` with 477 tests, zero failures and zero skipped. The dashboard ran through `psql` against disposable PostgreSQL. Integration fixtures projected a 5,000 ms inbox duration from seeded timestamps and kept a measured charge of 7 USD millionths distinct from 27 USD millionths of budget usage including an uncertain attempt. Tests also exercised direct and planned delivery correlation, replay, budget denial, poison and overdue alerts, observer permissions, and log redaction. The timings and amounts in these tests come from synthetic data.

The lifecycle correction passed `./gradlew --offline test --tests '*GitHubWebhookIntegrationTest' --tests '*DatabaseIntegrationTest'`. Signed webhook fixtures cover closure, reopening, draft conversion, readiness, and late delivery of an older close. The correction updates the draft of V25 in this PR. An earlier disposable database created from that draft has a different checksum.

The alert follow-up passed 49 tests with `./gradlew --offline test --tests '*DatabaseIntegrationTest' --tests '*GitHubWebhookIntegrationTest' --tests '*JdbcDomainEventQueueIntegrationTest'`. Regression coverage includes the latest policy for each review stage, allowlisted terminal errors visible to an observer, and dead-letter timestamps after a rejection, exhausted retry, or expired final lease.
