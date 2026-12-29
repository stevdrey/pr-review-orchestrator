# Deploy and operate PR Review Orchestrator

**Staging and production unverified.** This reference deployment for [issue #40](https://github.com/stevdrey/pr-review-orchestrator/issues/40) starts with a private, database-only service. No hosted environment, deployment pipeline or live dispatch authorization is supplied. Use the [local drill results](verification.md) and qualify each enabled path in a separate staging environment before rollout.

| Operator task | Procedure |
| --- | --- |
| Prepare an upgrade or recover a database | [Backup, restore and rollback](recovery.md) |
| Replace a credential or contain a leak | [Rotation and revocation](credentials.md) |
| Stop an outage, investigate dead letters or resume work | [Incident response](incidents.md) |
| Handle sensitive data and retire an installation | [Retention and deletion](retention.md) |

## Production topology

- Run the [Spring Boot service](../architecture/overview.md) as an unprivileged identity on a private host. Use a read-only release, a clean working directory, resource limits, a synchronized clock and a supervisor that drains traffic on shutdown. Start with one instance. Scheduled work runs inside each enabled service process.
- Put a trusted HTTPS proxy on the same host for the loopback example below. Deny all public routes except **POST `/webhooks/github`** when activated. Preserve the raw body and GitHub headers, limit size, rates and read time, disable caching and automatic retries, and forward the actual response. Strip untrusted forwarding headers. Protect any cross-host hop with authenticated TLS.
- Keep `/actuator/health` private. Give the [dashboard](../development/operator-dashboard.md), [owner console](../development/owner-controls.md) and [MCP](../development/mcp-tools.md) separate private HTTPS access rules, grants and explicit opt-ins. Never expose the backend port directly.
- Use one private PostgreSQL 17 primary for all writers sharing quotas and replay protection. Require encrypted storage, verified TLS, restricted network access, monitored backups and a fenced failover procedure. Keep staging databases, secrets, Apps, callback destinations and identities separate. [Compose](../../compose.yaml) supplies a disposable development database only.
- Default-deny outbound traffic. Permit the database and only approved adapter destinations. Restrict callback DNS and resolved addresses. Mount credentials from a secret manager for the consuming identity only. Keep arbitrary PR code off the service host. [Fix and CI repair](../development/fix-worker.md) use a separate qualified rootless worker VM and scoped CLI logins.

## Release procedure

1. Record the approved commit, JAR digest, configuration revision, JVM build, expected Flyway version and rollback artifact in the private release record. Use a clean checkout on a trusted build host with Docker. Follow the [Java runtime checks](../security/java-runtime.md) **before** launching Gradle. Require stable Java 27 at least `27.0.1.1+4` for build, application and rollback.

   ```sh
   git rev-parse HEAD
   ./gradlew --version
   ./gradlew verifyJavaRuntime
   ./gradlew clean build
   python3 -B ops/ci/verify_database.py
   sha256sum build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar
   ```

   Stop on any failed check. Promote the same executable JAR by digest. Verify it against the trusted release record on the destination. Keep the previous known-good version available.

2. On upgrade close ingress, stop all writers including command launchers and independently scheduled deliveries, and [verify a recovery point](recovery.md). Record the GitHub delivery gap. On first install use an empty database. The DBA provisions a dedicated migration owner, a separate runtime login and named roles for administration, backups, observation and operator functions. Deny schema creation to untrusted roles. Keep runtime logins free of DDL, role management, ownership and superuser privileges.

3. Migrate once on a host isolated from traffic and provider egress. Inject `DB_URL` (JDBC URL with `sslmode=verify-full` and a trusted root), `DB_USER` and `DB_PASSWORD` for the migration owner through the supervisor. Use a clean environment without optional profiles, feature flags or inherited Spring overrides. Set `JAR` to the verified absolute path. Run the ordinary service with its packaged configuration.

   ```sh
   "$JAVA_HOME/bin/java" -jar "$JAR" --spring.config.location=classpath:/application.yaml \
     --server.address=127.0.0.1 --server.port=18080
   ```

   This is a long-running process. Wait for successful startup, verify Flyway validation and successful history through **V38** for this revision, then stop it gracefully and withdraw the migration credentials. Check again on a staging clone for zero pending migrations. A checksum mismatch, unexpected version or failed migration blocks promotion. Follow [rollback](recovery.md#rollback).

4. Grant the runtime database connection and schema usage. Add only permissions for the enabled paths. For [ingress](../github/webhook-ingress.md) include membership reads and row locks on both authorization tables, and insert and duplicate lookup on `inbox_events`. Keep membership decisions with the administrator. Test lock privileges with the actual restricted login. Consult the [owner and worker grants](../development/owner-controls.md#activate-privately), [usage ledger](../development/provider-usage-budget.md#configure-and-inspect-quotas) and [policy operator](../development/repository-review-policy.md#operate-the-policy) before activation. Apply grants for the V38 views even to relevant workers with the console disabled.

5. Start the verified JAR with the **runtime** credentials against the same verified schema. Disable runtime migration only after the separate migration gate succeeds. Repeat that gate for every upgrade.

   ```sh
   "$JAVA_HOME/bin/java" -jar "$JAR" --spring.config.location=classpath:/application.yaml \
     --server.address=127.0.0.1 --server.port=8080 --spring.flyway.enabled=false
   ```

   From the same host check `curl --fail --silent --show-error --max-time 5 http://127.0.0.1:8080/actuator/health`. Require HTTP 200 and `status` equal to `UP`. Check that disabled routes are unavailable and that no outbound work starts. Health covers the application and database connection. It cannot prove permissions, schema compatibility, current PR state, provider access or review readiness.

### Ingress-only permissions

For an existing login named `orchestrator_runtime` with database connection rights, the DBA can grant the following in the `public` schema. The [membership query](../../src/main/java/io/github/stevdrey/prrevieworchestrator/adapters/persistence/JdbcInstallationAuthorization.java) takes `FOR SHARE` locks. [PostgreSQL requires update privilege](https://www.postgresql.org/docs/17/sql-select.html) on at least one column of each locked table. This example allows timestamp writes for locking. Verify that no inherited role grants updates to `status`, `enabled` or the identifiers.

```sql
GRANT USAGE ON SCHEMA public TO orchestrator_runtime;
GRANT SELECT (installation_id, status), UPDATE (updated_at)
    ON public.installations TO orchestrator_runtime;
GRANT SELECT (installation_id, repository_id, enabled), UPDATE (created_at)
    ON public.installation_repositories TO orchestrator_runtime;
GRANT INSERT (id, delivery_id, event_type, event_action, installation_id, repository_id, pr_number,
              head_sha, payload_sha256, correlation_id, verified_at, pr_draft, pr_updated_at),
      SELECT (delivery_id, event_type, event_action, installation_id, repository_id, payload_sha256, correlation_id)
    ON public.inbox_events TO orchestrator_runtime;
```

## Admit traffic in stages

- Keep the private baseline until each gate passes. Supply reviewed settings through a protected `--spring.config.additional-location=file:/run/orchestrator/service.yaml` on the runtime launch. Restart after configuration changes. Never inherit sandbox configuration.
- Provision the exact [allowlist and live membership](../github/app-setup.md#two-independent-local-authorization-layers). Enable [signed ingress](../github/webhook-ingress.md) independently of outbound App authentication. In staging verify a signed ping (204), bad signature (401), denied pair (403), approved delivery (202) and replay (200 with the same correlation and one row). Check the public proxy denies access to every private route. Restore traffic only within measured backlog capacity.
- Validate private grants and denial after revocation. Set up the [observer and alert monitor](../development/review-observability.md) separately. Alert on monitor failure, health loss, increasing queue age, exhausted storage, missed backups, new poison events, orphaned reviews and accounting holds. Test the private escalation path.
- Keep [dispatch](../development/durable-dispatch.md), notifications, callbacks, publishing and providers disabled until individually qualified. General dispatch requires approved planner and gateway implementations. Verify the [provider limits](incidents.md#reconcile-before-resuming), original and current policy, per-attempt bounds, caps, fresh SHA and CI, both kinds of feedback and human approvals. Review the eligible backlog before starting any worker. No automatic merge.
- Record observed latency, queue growth, duplicate counts, charges, failures and the rollback decision against the release and head SHAs. Stop on unexplained effects, failed authorization or missing evidence. Follow [incident response](incidents.md) before reopening any path.
