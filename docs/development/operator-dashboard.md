# Private operator dashboard

[Issue #38](https://github.com/stevdrey/pr-review-orchestrator/issues/38) adds a browser view under [ADR 0015](../adr/0015-operator-dashboard.md). The route is disabled by default. It has no controls to run providers, edit policy, approve, merge or resolve findings.

When [owner controls](owner-controls.md) are separately enabled, each PR links to a private page that requires its own owner credential. Viewer grants retain read-only access.

## Enable for a private deployment

1. Apply Flyway migrations through V38 with the migration owner. The dashboard reads the `owner_inline_dispositions` view to display finding status even when owner controls are disabled. Keep the runtime login separate from the database owner and provisioning administrator. Browser users need no database access.
2. Configure the [deployment allowlist and active membership](../github/app-setup.md) for each exact pair. The service needs its usual membership read and row-lock privileges and read access to PR state, transitions, review requests, cycles, findings, evidence sources and snapshots, and general feedback dispositions. For explicit grants, add these privileges to the existing runtime role, replacing `orchestrator_runtime` with its actual name.

   ```sql
   GRANT SELECT, UPDATE (viewer_role) ON dashboard_viewer_grants TO orchestrator_runtime;
   GRANT SELECT ON operator_provider_usage, operator_review_alerts TO orchestrator_runtime;
   GRANT SELECT ON owner_inline_dispositions TO orchestrator_runtime;
   ```

   PostgreSQL requires update privilege on at least one column for `FOR SHARE`. The only permitted value of `viewer_role` is `VIEWER`. Keep the other columns, inserts and deletes under administrator control. Keep the deployment-wide [SQL observer](review-observability.md) separate.
3. Serve only `/operator/dashboard/` on a dedicated private HTTPS origin. Block public ingress, disallow shared caches, limit request rates and redact the Authorization header in every log and trace. Keep SQL parameter logging off. Require TLS at the application or a trusted proxy with an isolated backend. Only trust forwarding headers from that proxy. Plain HTTP is accepted solely from loopback for local use. A loopback proxy must enforce HTTPS for clients.
4. Set `orchestrator.dashboard.enabled=true` and restart. For a local smoke test with [database configuration](database.md) exported and a disposable, enabled pair, use the following command.

   ```sh
   ./gradlew bootRun --args='--server.address=127.0.0.1 --orchestrator.dashboard.enabled=true --orchestrator.github.repositories.101[0]=1001'
   ```

## Grant and revoke access

Verify the actor and their current repository permissions independently. Use a secret manager to generate 32 random bytes encoded as 64 lowercase hexadecimal characters. Use a fresh password for one actor and one session. Never reuse GitHub, MCP or provider credentials. Compute the SHA-256 of the **ASCII password** without a newline. This local command prompts without echoing and prints only the digest.

```sh
python3 -c 'import getpass, hashlib, re
password = getpass.getpass("Dashboard password: ")
if not re.fullmatch("[0-9a-f]{64}", password): raise SystemExit("Invalid format")
print(hashlib.sha256(password.encode("ascii")).hexdigest())'
```

In a trusted administrator psql session, bind the digest and verified numeric IDs. Repeat the insert for each approved pair in the same session. Grants expire within 15 minutes of issuance.

```sql
\prompt 'Password digest: ' digest
\set actor 17
\set installation 101
\set repository 1001
INSERT INTO dashboard_viewer_grants
    (token_sha256, actor_id, installation_id, repository_id, expires_at)
VALUES (:'digest', :actor, :installation, :repository, clock_timestamp() + interval '10 minutes');
```

Deliver the password privately to the verified operator. Open `/operator/dashboard/` on the private origin, or [the local dashboard](http://127.0.0.1:8080/operator/dashboard/) for the loopback example. Enter the numeric actor ID and password in the browser's Basic authentication prompt. Keep credentials out of URLs, shell arguments, screenshots and saved browser passwords. Use a private browser window and close all private windows after use. The browser can reuse credentials during the session.

Revoke immediately when access changes or a credential may have leaked. This command revokes every pair issued for that password.

```sql
UPDATE dashboard_viewer_grants SET revoked_at = clock_timestamp()
WHERE token_sha256 = :'digest' AND revoked_at IS NULL;
```

The deployment administrator owns grant issuance, revocation and cleanup. There is no automatic synchronization with GitHub permissions. To disable the dashboard, set `orchestrator.dashboard.enabled=false`, restart and revoke outstanding viewer grants. Retain the schema through V38 and the owner action journal. Existing review state and accounting remain intact.

## Read the dashboard

- **Scope.** Choose an installation and then a repository. The first permitted pair is selected by default. Each selection and refresh repeats the viewer, allowlist and active membership checks. Every page uses one repeatable-read snapshot with a five-second transaction deadline.
- **Daily usage.** The [metered ledger](provider-usage-budget.md) supplies UTC admission-day totals for the selected pair across all PRs and heads, including attempts without a tracked PR state. Measured USD counts accepted terminal reports. A dash means none are available. Budget used and charged tokens include holds on unsettled attempts. Each PR shows its own daily amounts across heads. Quotas can span installations and repositories, so this scoped view cannot determine remaining capacity.
- **Alerts.** The count includes all visible [alerts](review-observability.md#monitor-alerts). The list shows up to ten entries, with active accounting holds first and the newest entries first within each group. A hold stops metered calls across the database. When the selected pair has a hold, the dashboard shows its own reports and omits external reports. When only other pairs have holds, one `ACCOUNTING_HOLD` entry marked `DATABASE_WIDE` appears without the source, PR, SHA or time. After all holds clear, the list returns to chronological order, newest first. Historical dead letters can refer to older heads. Installation-only events are omitted.
- **Pull requests.** Ten PRs per page, ordered by descending number. The full head, lifecycle, CI and intervention come from the current local aggregate. Requests count every review request reserved for that SHA, including unsent ones. Planned commands count once they reserve a request. Expand findings for kind, severity and effective status. The [MCP projection](mcp-tools.md) retains outstanding findings across heads. Open and acknowledged findings remain pending, even on resolved threads. Source bodies, paths, arbitrary labels, billing identifiers and diagnostics stay out of the page.
- **Freshness.** Refresh manually to see new committed state. Live GitHub reconciliation, native Codex completion and per-review billing remain unverified. Comment receipts, subscription entitlements and sandbox reservation units cannot establish a USD charge. The dashboard invokes no providers.

A disabled route returns 404. Invalid or unauthorized credentials and unavailable scopes share a 401 response. Invalid filters return 400 and cleartext network requests return 403. A failed snapshot returns 503 without partial data. Retry once with a fresh grant and check the service's database connectivity and access rights if failures persist.

## Verification

### Dashboard grants with owner controls disabled (PR #97)

With one tracked PR and a restricted runtime login on disposable PostgreSQL 17.11, the packaged dashboard returned HTTP 503 on V37 and on V38 without `SELECT` on `owner_inline_dispositions`. After applying the grants above, the same request returned HTTP 200 and displayed the PR head. The login still had no read access to `owner_actions` or `owner_grants`.

### Active accounting holds (PR #96, F01)

`./gradlew --offline test --tests '*Dashboard*Test' bootJar` passed all 16 dashboard tests (one controller test and 15 integration tests). Six PostgreSQL cases cover local, external and simultaneous holds with nine or ten newer dead letters. Before the fix, ten newer events hid the local hold in both local and mixed cases. The tests verify priority, the visible total, the ten-row limit, external redaction and ordering after clearance.

Chrome on loopback with a restricted database login showed the active hold first among ten displayed rows out of 11 alerts. Switching to another repository showed one anonymous warning. The 390 and 1350 pixel layouts both fit without horizontal scrolling.

### Earlier verification

At `3df4d1b`, the suite contained ten dashboard tests (one controller test and nine integration tests), including external hold visibility and locale-independent formatting. [Java CI](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/51016143400) passed for that revision.

At `a79a4d8`, `./gradlew --offline test --tests '*Dashboard*Test'` passed eight tests on Java 27.0.1.1+4. HTTP tests used disposable PostgreSQL with synthetic data. A PR with 7 measured USD millionths and 20 held showed 27 budgeted. Another 100 millionths without a tracked state raised the pair totals to 107 measured and 127 budgeted. Prior-day and foreign-scope entries were excluded. Tests covered concurrent ledger and SHA changes, expiry while waiting for a database lock, revocation, unavailable accounting, filter manipulation and protected data exclusion. The default-route test runs in `DatabaseIntegrationTest`.

The packaged JAR applied migrations in disposable PostgreSQL. A second launch used a restricted database login, no Flyway privileges and synthetic fixtures. Chrome authenticated on loopback, switched repositories and installations, expanded findings and refreshed the page. The 390 and 1350 pixel layouts fit without horizontal scrolling. Production TLS, proxy configuration, browser credential management, load and live provider behavior were outside this verification.

On 2026-12-22, `./gradlew --offline clean build` passed after updating the V5, V6, V13 and V14 upgrade fixtures to use the shared V37 migration count. Gradle reported 916 passing tests, zero failures or errors and four opt-in skips (three Podman worker cases and one packaged repair canary). `python3 -B ops/ci/verify_database.py` confirmed 30 successful PostgreSQL tests in the required database suite.
