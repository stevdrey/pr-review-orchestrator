# Owner controls and audit history

[Issue #39](https://github.com/stevdrey/pr-review-orchestrator/issues/39) adds an opt-in private console under [ADR 0016](../adr/0016-owner-controls.md). The [operator dashboard](operator-dashboard.md) stays read-only. An owner grant covers all tracked PRs of one installation and repository pair.

## Activate privately

1. Back up the database, stop old review workers and apply Flyway V38. Upgrade **every** worker before relying on the emergency stop. Preserve the new journal across restarts. See [database recovery](database.md).
2. Configure the [deployment allowlist and active installation membership](../github/app-setup.md). Use a private HTTPS origin with rate limits, no shared cache, no third-party content and no logging of credentials, form bodies or SQL parameters. Forward traffic only from a trusted proxy. Plain HTTP is limited to loopback. A loopback proxy must enforce HTTPS itself.
3. Set `orchestrator.owner.enabled=true`. With `orchestrator.dashboard.enabled=true`, each PR links to the owner page. Each route also works independently. Both default to disabled.
4. For fresh head checks, configure the [GitHub App](../github/app-setup.md) with `orchestrator.github.enabled=true` and pull request read access. Each check requests one repository and the metadata and pull request read permissions. The adapter validates the repository and PR identities, reads the full SHA and state and attempts to revoke the token. It never accepts a host or repository name from a form.

The trusted runtime needs its existing membership, review state, evidence, policy read, disposition and transition privileges, including inserts from the domain event and notification triggers. Use a separate migration owner and grant administrator. For a deployment using explicit grants, add the following privileges to the appropriate runtime roles.

```sql
-- Review admission, queue claims, final sends and owner console
GRANT SELECT ON owner_review_switches TO orchestrator_runtime;
-- Every reader of effective findings, including dashboard and MCP
GRANT SELECT ON owner_inline_dispositions TO orchestrator_runtime;
-- Owner console only
GRANT SELECT, UPDATE (owner_role) ON owner_grants TO orchestrator_runtime;
GRANT SELECT, INSERT ON owner_actions TO orchestrator_runtime;
```

The fixed `owner_role` permits row locking without granting credential or scope edits. Keep journal update, delete and truncate privileges away from the application. Browser users need no database access.

## Issue and revoke an owner credential

Independently verify the human identity and current repository ownership. Generate a **new** 32-byte random password encoded as 64 lowercase hexadecimal characters. Never reuse a viewer, MCP, GitHub or provider credential. Compute the digest using the [local password helper](operator-dashboard.md#grant-and-revoke-access). Hash the ASCII password without a newline. Give the password only to the verified owner through a private channel.

In an administrator psql session, use the verified numeric actor, installation and repository IDs. Each grant expires within 15 minutes.

```sql
\prompt 'Owner password digest: ' digest
\set actor 17
\set installation 101
\set repository 1001
INSERT INTO owner_grants (token_sha256, actor_id, installation_id, repository_id, expires_at)
VALUES (:'digest', :actor, :installation, :repository, clock_timestamp() + interval '10 minutes');
```

Open `/operator/owner/101/1001/39` for PR 39 in this example. Use the numeric actor ID and owner password in the **Review owner** Basic challenge in a private browser window. Close the private windows after use. Revoke immediately when access changes or the session ends.

```sql
UPDATE owner_grants SET revoked_at = clock_timestamp()
WHERE token_sha256 = :'digest' AND revoked_at IS NULL;
```

There is no automatic synchronization of GitHub ownership. Revocation blocks future actions, including the use of outstanding approvals. It cannot recall viewed data or undo a committed decision.

## Choose an action

Verify the installation, repository, PR, local head and version. Expand a control and provide a short reason, up to 240 characters. Reasons are visible to the repository's owners and retained in the audit journal. Keep credentials, code and private logs out of them.

| Control | Effect |
| --- | --- |
| Pause PR | Saves the current review stage and remains paused across pushes. Pending generic reviews wait for resume even if the local head lags behind GitHub. Planned reviews wait while their SHA matches the local head. |
| Approve resume | Permits one local resume for up to five minutes or until grant expiry, whichever comes first. Only the same owner grant, PR, SHA and version can use it. |
| Revoke approval | Cancels the unused approval. A new approval requires a new decision. |
| Resume PR | Consumes the approval and restores the saved stage using the [lifecycle guards](review-state-machine.md). Restoring readiness rechecks CI and findings. Request counts, spending and receipts remain intact. |
| Acknowledge or dismiss | Targets one stable finding and the source revision in its displayed evidence snapshot. Acknowledgment keeps it pending. Dismissal records a human decision. Neither action verifies code, resolves a GitHub thread or marks a review clean. |
| Stop repository reviews | Stops review sends, finding publication and new fix or CI repair attempts across this installation and repository. Pending review commands stay parked. Already claimed work still faces the final policy check. |
| Release emergency stop | Requires the latest switch ID and the current local head. Needs no GitHub read or open PR. Independent PR pauses and [operator policy holds](repository-review-policy.md) remain in effect. Changing the switch invalidates prior resume approvals. |

Every command checks the current local SHA and version under the PR lock. Pause, stop, release and revoke remain available if GitHub is offline. Other decisions require a fresh, matching, open, unlocked, non-draft GitHub observation. Local checks run again after the remote read. GitHub can advance after that read. Workers still need independent preflight checks before external effects.

The findings list pages through ten unambiguous normalized identities at a time. Verify the UUIDs against authorized evidence before acting. Ambiguous or legacy rows require reconciliation. [General feedback](general-feedback.md) keeps the existing audited revision rules. An inline decision survives unchanged evidence reads. It expires when the comment's body, update time or feedback classification changes, or the PR enters a new head visit, even on a return to the same SHA. The independent verifier retains its own evidence.

The emergency stop shares the repository policy lock with sends. A bounded in-flight call may finish before the stop commits. A stop or release can wait up to 100 seconds, and the page stays readable meanwhile. Allow for that wait in proxy timeouts. If a response is lost, retry the original form. Work on the PR used to submit the stop, and new sends in the repository, can time out and retry during the wait. Check the audit entry before relying on the stop.

If an emergency stop is active at settlement, a repair submitted as `PROPOSED` is recorded as `STALE`. Other outcomes, including `NO_PATCH` and `TIMED_OUT`, retain their reported status. The stop does not terminate containers, stop notifications or stop domain event delivery. Use the [worker kill switch](fix-worker.md#budgets-kill-switch-and-recovery) for running repairs. Lifecycle changes still enqueue the usual events and eligible author notifications. No owner action can change budgets, dispatch a provider, approve on GitHub or merge.

## Audit and recovery

The page shows the latest 20 decisions for the PR and repository switch, including authenticated rejections. Expand an entry for the expected SHA, version, command and target IDs. For older decisions, a trusted administrator can inspect the journal with the same scope variables and a PR number.

```sql
\set pr 39
SELECT occurred_at, actor_id, pr_number, head_sha, head_version, command_id, action,
       target_id, snapshot_id, reason, approval_until, outcome
FROM owner_actions
WHERE installation_id = :installation AND repository_id = :repository
  AND (pr_number = :pr OR action IN ('STOP_REVIEWS', 'RESTORE_REVIEWS'))
ORDER BY action_order DESC;
```

A signed POST carries a one-time command UUID. A committed exact retry returns its original result. Changed content under the same UUID is rejected. Invalid credentials, malformed submissions and failed form authentication never become owner decisions. A database failure rolls back the transaction or leaves the client uncertain about commit. Inspect the journal and retry the original form after an ambiguous response.

| HTTP result | Operator response |
| --- | --- |
| 303 | Follow the redirect to inspect the new state and audit trail. |
| 400, 401 or 403 | Check the private connection, owner grant and unmodified form. Supply a nonblank reason. |
| 404 | Check feature activation and the locally tracked PR. |
| 409 | Refresh the page and re-evaluate the current head, version, holds and target. |
| 503 | Check the journal, GitHub read capability, database access and lock contention. A recorded `HEAD_UNAVAILABLE` requires a fresh decision after recovery. |

To disable the console, revoke grants, set `orchestrator.owner.enabled=false` and restart. Keep V38 and its journal. Existing stops remain active on upgraded workers. Before reverting to an older binary, stop automation and reconcile active holds and decisions. Older workers cannot enforce the new stop. Retention and protection against a privileged database administrator remain deployment responsibilities.

## Verification

### Initial implementation (`b9f3925`)

```sh
./gradlew --offline test --tests '*Owner*Test' --tests '*RepositoryPolicyIntegrationTest.owner*' --tests '*GitHubCredentialsTest.ownerHead*' bootJar
```

The focused run passed 14 tests on Temurin 27.0.1.1+4 and disposable PostgreSQL. It covered viewer and scope denial, tampered forms, stale approvals and findings, concurrent replay, rollback, expiry, pauses and a concurrent send on another PR. A loopback GitHub fixture checked token scope, PR identity, malformed responses and token revocation.

The packaged JAR migrated a disposable database and then ran with a restricted runtime login, Flyway disabled and no GitHub credentials. Chrome submitted a PR pause and a repository stop. Both returned 303 and recorded one applied entry each, at versions 0 and 1.

A second Chrome run used the compiled application with a synthetic `PullRequestHead` bean, one general finding and the restricted runtime login. It exercised all eight controls in nine submissions, including a second approval after revocation. PostgreSQL recorded nine applied actions. The PR returned to `REVIEWING` at version 2 and the repository stop was released. The 390 and 1300 pixel layouts fit without horizontal scrolling. Live GitHub access, production TLS, proxy configuration, account ownership synchronization, provider entitlement, billing and dispatch were outside these tests.

On 2026-12-28, `./gradlew --offline clean build` completed in 9 minutes 5 seconds. Gradle reported 938 passing tests, zero failures or errors and four opt-in skips covering three Podman cases and one packaged CI repair canary. `python3 -B ops/ci/verify_database.py` confirmed all 30 required PostgreSQL tests.

### Owner stop, pause and dismissal fixes (`0a75522`)

The local `./gradlew --offline clean build` reports recorded 945 tests, with 941 passing, four opt-in skips and zero failures or errors. `python3 -B ops/ci/verify_database.py` confirmed all 30 required PostgreSQL tests. [Java CI](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/52250784981) passed on the PR test merge `04c935f`, including the PostgreSQL verification step. The Chrome checks were not repeated for this revision.
