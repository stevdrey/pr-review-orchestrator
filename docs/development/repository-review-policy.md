# Repository review policy

[Issue #27](https://github.com/stevdrey/pr-review-orchestrator/issues/27) adds a policy for each stable installation and repository ID pair. Version `0` describes the implicit default. It permits zero automatic iterations, has empty stage and provider allowlists, and requires passing CI. Publish an explicit version before enabling review actions for a repository.

## Operate the policy

Use a dedicated PostgreSQL login for each operator identity. A database administrator provisions an active, enabled installation/repository pair and inserts a grant for the operator's login and attributed actor ID. Give the login database connection, schema usage and execution rights on the two scoped policy functions. Keep table privileges and schema ownership with the service and database administration roles. The runtime service login needs read access to the version table for dispatch.

Example for schema `public`, database role `pro_review_alice`, installation `101`, repository `1001` and actor `42`.

```sql
GRANT USAGE ON SCHEMA public TO pro_review_alice;
GRANT EXECUTE ON FUNCTION public.read_repository_review_policy(bigint, bigint, bigint, boolean)
TO pro_review_alice;
GRANT EXECUTE ON FUNCTION public.append_repository_review_policy(
    bigint, bigint, bigint, text[], text[], boolean, text, integer, integer, integer, boolean, bigint, text
) TO pro_review_alice;

INSERT INTO public.repository_review_policy_operators (installation_id, repository_id, database_role, actor_id)
VALUES (101, 1001, 'pro_review_alice', 42);
```

Run the application migration before using the operator command. Set `DB_URL`, `DB_USER` and `DB_PASSWORD` for the operator login through the deployment's usual secret configuration. Use the deployment's paired GitHub allowlist and set the target and actor in trusted Spring configuration. For example, with the bootstrap pair above in a local deployment.

```sh
export SPRING_APPLICATION_JSON='{"orchestrator":{"github":{"repositories":{"101":[1001]}},"repository-policy":{"operator":{"installation-id":101,"repository-id":1001,"actor-id":42}}}}'
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar repository-policy show
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar repository-policy configure 0 3 true BASELINE codex America/Costa_Rica 22:00 06:00
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar repository-policy pause 1
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar repository-policy resume 2
```

- `configure EXPECTED_VERSION CAP REQUIRE_PASSING_CI STAGES PROVIDERS [ZONE START END]` publishes validated settings and preserves the repository hold. The cap is 0–6. A lower deployment cap still applies where configured. Stages are `BASELINE` and `DEEP`. Use comma-separated allowlists, or `-` for an empty list. Provider IDs use lowercase letters, digits, underscores or hyphens.
- `pause EXPECTED_VERSION` and `resume EXPECTED_VERSION` append versions while retaining the policy settings. Resume releases the repository hold. A PR-level human hold or iteration stop still requires its existing lifecycle procedure.
- `show` returns the current version, settings and hold. After `STALE_VERSION`, review the latest settings before deciding whether to retry against the new version.
- Quiet hours form a daily interval in an IANA time zone registered in V21 from the Java 27 time-zone catalog. The start is inclusive and the end is exclusive. Overnight windows are supported. Omit all three fields to remove the interval. The worker reads the database clock and evaluates the resulting local time.
- `REQUIRE_PASSING_CI=true` requires persisted passing CI for the exact current head even on the first review. With `false`, existing CI gates still apply, including the mandatory native re-review and readiness gates. The policy does not define individual workflow identities.
- Database administrators can query `repository_review_policy_versions` for the scope, version, operator actor, operation and server time. Removing the scoped grant revokes both policy functions for that repository, including SQL calls made outside the CLI. The CLI also requires the configured allowlist. PostgreSQL checks live membership, the login and actor, and validates provider IDs and the time zone before committing a version.

## Effect on review work

The generic `REQUEST_REVIEW` outbox path, planned Codex re-reviews and standalone review requests use the policy. The outbox command and durable reservation each retain a scoped immutable version reference. The dispatcher checks both the original and live settings before a new effect. A policy change leaves receipt and evidence reconciliation available and never rewrites earlier action or audit metadata.

A repository pause parks pending review commands, including intents admitted while the pause is active. Resume makes them eligible for claim under the same original version and the applicable live gates. Only the live hold applies after resume.

A PR pause keeps all pending generic review commands in the queue without consuming attempts. The local head can lag behind GitHub. After resume, the dispatcher reconciles the remote head and any earlier effect before deciding whether to send or cancel. Planned reviews wait only while their SHA matches the paused head, so superseded plans can still settle.

Lease-expired in-flight commands and exhausted leases are still reclaimed or dead-lettered during a pause, so receipts can be reconciled. A pause that commits before an already-claimed command reaches its send fence can stop it. A known unsent command stopped at the fence can settle as `CANCELLED` with `POLICY_DENIED`. Such an action retains its deduplication key. A pause that waits for an effect already inside the fence takes effect after that bounded transaction. For native requests, inspect `NOT_SENT` reservations and their pinned policy version. Pending effects denied due to a changed policy settle under the existing terminal/retry semantics. Quiet hours do not drop work: intents are still admitted, and a provably unsent command returns to `PENDING` (journaled `RETRY` / `POLICY_DENIED`) until the latest active window ends. Each deferral uses one attempt; a deferral on the final attempt settles as `CANCELLED` / `POLICY_DENIED`. Intents denied for stage, provider, cap or CI reasons are logged with metadata only.

Generic gateways own their bounded provider effect inside the queue transaction. Native Codex calls use their own reservation and send transactions through the dedicated worker or an approved standalone entry point. Calling the native store from a generic gateway is rejected with `UNSUPPORTED_COMMAND` before a reservation or send. The planner skips new intents and native reservations deny with `LIMIT_REACHED` while queued outbox slots or a lower repository cap fill the effective cap. Only consumed reservations at the deployment limit stop the PR with `ITERATION_LIMIT`. When capacity becomes available, the next eligible event can plan the review. A stored quiet-hours zone that the running JVM no longer recognizes fails closed as the denying default. Publish a replacement with `configure`.

The lifetime iteration cap counts retained reservations and outstanding or potentially applied review intents that do not already have a matching reservation. Generic dispatch and native review requests compare total occupied slots with the lower of the pinned and live caps before a new send. Native reservations also apply that cap before allocating a slot, while a planned request replaces its own outbox slot. Historical reservations and uncertain effects retain their slots. Provider authorization, SHA verification, PR readiness, idempotency and budget approval remain independent gates. Existing evidence ingestion, author notification and event delivery keep their own controls.

## Rollout and verification

V21 leaves policy references empty on pre-upgrade work. A historical receipt or deduplication key remains valid. A historical unsent permit cannot authorize a new effect and is never assigned a policy retroactively. Before enabling a review worker after rollout, provision the scoped grant and explicitly publish policy. To roll the binary back, stop review writers and dispatch, retain V21 and the audit data, and keep automation disabled on the older binary.

The local PostgreSQL suites cover concurrent operator edits, unauthorized roles and actors, immutable policy references, replay, quiet hours, denied sends, queue pause/resume and policy propagation through the planned Codex flow. GitHub/Codex integration tests use local fixtures. Live Codex entitlement and accounting, native MCP review dispatch and approval for additional providers remain unsupported by this feature. The [provider usage ledger](provider-usage-budget.md) provides a separate financial budget gate for metered adapters.

### Latest implementation verification

On 2026-11-28, the implementation at `8cc38a897a40b6ebb25e14f244b34615f4f818c6` passed `./gradlew --offline clean build` with **443 tests**, zero failures, errors, or skips on JDK 27 and disposable PostgreSQL. Java CI and both CodeQL analyses passed for that same SHA. [Implementation commit](https://github.com/stevdrey/pr-review-orchestrator/commit/8cc38a897a40b6ebb25e14f244b34615f4f818c6) · [Java CI](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/46119302854) · [CodeQL](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/46119300048)

The focused Gradle run on the same SHA passed **14 tests** with zero failures, errors, or skips. It covers rejection of a native request within generic dispatch before any reservation or POST, planning after a tentative slot frees or a repository cap rises, a PR stop after deployment-cap exhaustion, and quiet-hours deferral. Fixed-instant cases cover both occurrences of a repeated hour, a spring-forward gap, overnight intervals, and finding the next release when the current window has already ended.

```sh
./gradlew --offline test \
  --tests '*RepositoryReviewPolicyTest' \
  --tests '*FeedbackLoopSandboxIntegrationTest.genericWorkerRejectsANestedNativeAdapterBeforeReserving' \
  --tests '*FeedbackLoopSandboxIntegrationTest.plannerCapacityDenialAllowsLaterEligibleWorkWithoutAPrStop' \
  --tests '*FeedbackLoopSandboxIntegrationTest.currentCiAndDispositionsMustPassBeforeBudgetCanPermitAnIntent' \
  --tests '*DurableDispatchIntegrationTest.quietHoursDeferAQueuedCommandUntilTheWindowEnds' \
  --tests '*RepositoryPolicyIntegrationTest.quietHoursDeferNativeRequestsInsteadOfDenyingThem'
```

### Historical verification

| Implementation commit | Full suite | Coverage added |
| --- | --- | --- |
| `b613e52` | 419 passed | Initial policy, including the operator CLI with a dedicated database login. |
| `b18a993` | 420 passed | A higher live cap cannot authorize a generic send that exceeds its pinned cap. [Review thread](https://github.com/stevdrey/pr-review-orchestrator/pull/79#discussion_r4725562728) |
| `346b2d7` | 422 passed | Native reservation and retry checks include slots occupied by generic commands. [Review thread](https://github.com/stevdrey/pr-review-orchestrator/pull/79#discussion_r4725631638) |
| `fac0e10` | 424 passed | Reject invalid policy writes. Enforce scoped operator reads, writes, and revocations in PostgreSQL. |
| `ee2b1f0` | 432 passed, as reported in the PR | Park and defer review work under repository policy. [Implementation report](https://github.com/stevdrey/pr-review-orchestrator/pull/79#issuecomment-7235195756) |
| `3b447d3` | 1 failure across 442 tests | The full run found an overnight end-boundary regression. The `8cc38a8` follow-up restored next-window lookup and added a DST-overlap case. |
