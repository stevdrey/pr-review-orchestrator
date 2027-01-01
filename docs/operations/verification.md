# Recovery drills and evidence

[Issue #40](https://github.com/stevdrey/pr-review-orchestrator/issues/40) · [Deployment](README.md) · [Incident response](incidents.md)

**Local verification only, 2026-12-29.** The tested code and SQL are recorded in `fa1f7d5eada6a536f0d93a474acd7db06bf80170` on main base `d77aca4855a77b10e1e0678d1bca04761437438c`. Tests used Temurin 27.0.1.1+4, Gradle 9.8.2, Linux amd64, Docker and the [pinned PostgreSQL 17.11 image](../../compose.yaml). All events, identities and credentials were synthetic. No live provider request, real repository action or production backup was used.

## Repeat the automated drills

Check both Java launchers and the [wrapper JVM](../security/java-runtime.md) first. Use Docker, Git, a populated Gradle cache and a loopback-capable test environment. Run from the repository root.

```sh
./gradlew --offline test \
  --tests '*DatabaseIntegrationTest.backupRestoresReplayProtectionAndOwnerStop' \
  --tests '*GitHubCredentialsTest.rechecksRevocationBeforeReleasingIssuedToken' \
  --tests '*FeedbackLoopSandboxIntegrationTest.sandboxRejectsSwappedReadScopesReadOnlyCommentWritesAndRevokedTokens' \
  --tests '*McpIntegrationTest.deniesUnknownExpiredRevokedAndCrossScopeGrants' \
  --tests '*GitHubWebhookSecurityTest.rotationReloadsFilesAndRetiredSecretsStopWorking' \
  --tests '*DurableDispatchIntegrationTest' \
  --tests '*JdbcDomainEventQueueIntegrationTest'
```

**51 tests passed in 1m 14s**, zero errors, failures or skips. Time includes Gradle tasks. The retry tests advance fixture availability to exercise the ceilings without waiting through real outage intervals.

| Drill | Observed result |
| --- | --- |
| [Database restore](../../src/test/java/io/github/stevdrey/prrevieworchestrator/DatabaseIntegrationTest.java) | `backupRestoresReplayProtectionAndOwnerStop` took 2.309 s in the focused JUnit report. A custom-format dump restored into a second empty database inside one container. The [summaries](recovery-check.sql) matched, all 38 migrations validated and zero ran again. The owner stop, revoked grant, `ATTEMPTED` request and unknown usage hold of 100 tokens and 200 USD millionths survived. Both a reused delivery ID and the same fingerprint under a new ID failed with SQLSTATE `23505`. |
| [Credential loss](credentials.md) | Revocation during issuance withheld the credential and made one authenticated DELETE to the fixture. The loopback GitHub server denied both retired tokens on their originally scoped reads (403) with zero comments. A revoked MCP grant returned 401. Reloading the webhook files rejected retired signatures. |
| [Poison events](incidents.md#investigate-a-poison-event) | A failing planner produced five sanitized `INTERNAL_ERROR` records and a terminal inbox row. A lost write response followed by a head change and unknown settlement ended `DEAD` with `REMOTE_UNCERTAIN` after five attempts and exactly one simulated write. Callback rejection and retry exhaustion raised terminal alerts on attempts one and five respectively. |

## Packaged service drill

The [release procedure](README.md#release-procedure) and [logical backup commands](recovery.md#quiescent-logical-backup) were also exercised manually across **two disposable clusters**. Use a synthetic enabled pair, a suspended installation and an approved synthetic PR event. Start with a non-superuser migration owner. Restart under a separate runtime login with Flyway disabled. Check the default routes, apply the [ingress grants](README.md#ingress-only-permissions) and test signed ingress. Stop the service, restore to the second cluster with precreated roles, reauthorize the test logins and repeat with a fresh secret and the same payload.

- Both clusters returned HTTP 200 and `UP` for migration and runtime launches on ephemeral loopback ports. The restored migrator reported no migration necessary. With optional routes off, the webhook, dashboard, owner and MCP paths returned 404.
- A valid ping returned 204, a bad or retired signature 401 and a foreign pair 403. The original delivery returned 202. Exact and renamed replays returned 200, including after restore. Each database contained one inbox row. The runtime lacked permission to change the installation status or enable membership.
- The final 240,617-byte archive, local transfer, checksum check, restore and summary comparison took **0.90 s** together. The suspended installation, worker table ownership and row security survived. The first rehearsal exposed an unsupported BusyBox long option. The documented `sha256sum -c` worked. Both containers were removed. This small fixture excludes provisioning, JVM startup and incident reconciliation time.

## Local build checks

- `./gradlew --offline clean build` completed in 7m 49s. Across 46 suites, 946 tests passed, four [opt-in Podman cases](../architecture/testing-strategy.md#auto-fix-abuse-cases-and-loop-termination) were skipped and none failed.
- `python3 -B ops/ci/verify_database.py` confirmed 31 passing PostgreSQL cases. Removing the restore case from a temporary copy of the report and adjusting the count caused the expected missing-test rejection.
- `python3 -B -m unittest discover -s ops/ci -v` passed seven checks and skipped the isolated old-JDK control. `python3 -B -m unittest discover -s docs/spikes/tests -p 'test_issue_*.py'` passed 21 checks with loopback sockets enabled. `python3 -B -m unittest discover -s ops/ci-repair` passed four checks.

## Qualification still required

Staging and production remain **unverified**. The local drill used loopback networking, temporary secrets and local administrative access for backup and restore. Qualify TLS, proxy isolation, secret delivery and issuer-side revocation, encrypted off-host recovery, WAL replay, failover, actual retention and deletion, prior-release rollback, load, alert routing and recovery objectives separately. Keep [unsupported provider paths](incidents.md#reconcile-before-resuming) disabled.

For each rehearsal record UTC start and end, operator, release SHA and digest, configuration revision, database and backup versions, approved scopes, expected and observed status codes, counts, recovery gap and time to safe resumption. Store only redacted evidence privately. Stop rollout on a failed drill or unresolved replay, authorization or accounting gap.
