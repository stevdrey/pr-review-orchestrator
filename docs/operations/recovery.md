# Backup, restore and rollback

**Staging and production unverified.** The [local drills](verification.md) cover logical restores within and between disposable PostgreSQL clusters. Use the [local database guide](../development/database.md) for Compose. Never run a local volume reset, Flyway clean, baseline or repair against a shared database.

## Recovery plan

Have the service owner and DBA approve a maximum data-loss interval (RPO) and time to resume safely (RTO) before launch. Include reconciliation time. Use automated encrypted base backups and continuous WAL archiving for [point-in-time recovery](https://www.postgresql.org/docs/17/continuous-archiving.html) when required by the RPO. Monitor archive gaps, backup age, capacity and restore failures. A daily dump alone can lose a day of work and its send receipts.

Keep an access-controlled, immutable copy outside the primary failure domain. Separate backup writers, restore approvers and key access. Preserve the role and ownership manifest, database settings, versioned release/configuration references and a private record of revocations and holds independently. [Logical dumps](https://www.postgresql.org/docs/17/app-pgdump.html) cover one database and omit cluster roles and tablespaces. Keep secret values in the secret manager. Follow the [retention schedule](retention.md).

Rehearse on an isolated cluster before each upgrade and regularly with the actual encrypted backup chain. Measure snapshot time, last recoverable commit, archive bytes, restore duration and total time until safe cutover. Alert the owner if the targets or any checks fail. Do not count an untested backup as recoverable.

## Quiescent logical backup

Use PostgreSQL 17 clients from a trusted admin host. The examples run from the repository root with protected libpq service definitions, verified TLS and noninteractive authentication. `pr-review-backup` selects the source database with read access to **all** data including the worker tables under row-level security. Keep these privileges away from the application. The [comparison query](recovery-check.sql) targets V38 in the active schema. Use the matching release's checks for an older source.

1. Block ingress and operator changes. Drain and stop every service instance, scheduler and operator launcher. Check database sessions and unfinished external operations. Preserve any uncertain receipts and isolate the old primary from new writers. The source must stay unchanged across the comparison and dump.
2. Set `PRIVATE_ROOT` to private encrypted storage outside the repository. Stop on any error, warning about omitted data, incomplete file or unexpected identity. Use a fresh directory for each run.

```sh
set -eu
umask 077
bundle=$(mktemp -d "${PRIVATE_ROOT:?}/pr-review.XXXXXXXX")
psql -XqAtw -d service=pr-review-backup -f docs/operations/recovery-check.sql > "$bundle/source.check"
pg_dump --no-password --dbname=service=pr-review-backup --format=custom --file="$bundle/database.dump"
pg_restore --list "$bundle/database.dump" > /dev/null
(cd "$bundle" && sha256sum database.dump source.check > SHA256SUMS)
```

3. Authenticate the manifest independently through the backup system. Record the recovery point, schema, application SHA, configuration revision, PostgreSQL version and key version with the private backup ID. Encrypt and transfer the bundle, verify the stored copy, then expire the working copy. The archive listing checks readability only. The checksum file alone cannot authenticate the source.

## Restore into isolation

1. Fence the original primary. Block application access, incoming traffic, credentials for integrations and all external effects on the recovery host. A dump can execute code on restore. Only use a trusted, authenticated backup. For physical recovery follow the platform's tested base-backup and WAL procedure to a **new** isolated cluster, verify its timeline and recovery point, then continue with the state and access checks below.
2. For a logical restore, independently verify the manifest and decrypt into a private directory. Set `bundle` to that directory. Recreate the original role names with login disabled, tablespaces, locale and encoding as appropriate. Use a trusted restore administrator able to restore original ownership and ACLs. The example assumes database owner `orchestrator_migrator` and a matching cluster locale. Configure `pr-review-recovery` for the dedicated recovery cluster. Confirm the host, port and administrator independently. The target database must **not exist**.
3. Run this block once. A failed create, restore or comparison stops promotion. Quarantine a failed target and start again on a fresh one. Never retry over it or pass `--clean`, `--no-owner`, `--no-acl` or `--enable-row-security`.

```sh
set -eu
umask 077
(cd "${bundle:?}" && sha256sum -c SHA256SUMS)
export PGSERVICE=pr-review-recovery
createdb --no-password --maintenance-db=postgres --template=template0 \
  --owner=orchestrator_migrator restore_check
pg_restore --no-password --exit-on-error --single-transaction \
  --dbname=restore_check "$bundle/database.dump"
psql -XqAtw -d restore_check -f docs/operations/recovery-check.sql > "$bundle/restored.check"
cmp "$bundle/source.check" "$bundle/restored.check"
```

Use an [empty database](https://www.postgresql.org/docs/17/backup-dump.html) and size the [restore transaction](https://www.postgresql.org/docs/17/app-pgrestore.html) for the target. Run the block in a dedicated shell and end the session afterward. Keep comparison results private. For physical recovery compare against the evidence for the selected point and account for any time difference.

## State and access checks

- Require successful matching Flyway history and checksums. A matching summary checks aggregates only. Compare critical records by scope, full SHA, version and idempotency key against independent evidence. Verify constraints, triggers, owner stops, policy versions, dead letters, command and notification receipts, publication fences, worker slots and accounting holds. Check sequence positions against recorded orders, especially owner actions, branch completions and usage reports. Require one budget policy and verify its caps and clearance watermark.
- Reapply current database access restrictions, database-level grants and settings. Check schema names and ownership of tables and security-definer functions, revocations from `PUBLIC`, [worker row security and scoped logins](../adr/0013-fix-worker-database-roles.md). In isolation enable only reapproved logins with current credentials. Confirm an allowed operation first, then check each restricted login is denied forbidden operations. Refresh planner statistics. Run the [isolated migration check](README.md#release-procedure) with the **matching** JAR and expect zero migrations before any planned upgrade.
- A restore can **undo a revocation**. Revoke restored owner, viewer and MCP grants before opening routes. Preserve referenced rows. Reapply suspensions, subscription revocations, deployment allowlists, operator removals, policy holds, repository stops and [deletion records](retention.md) from the independent record. Verify remote membership again. Use only current [credentials](credentials.md) and new approvals.
- Account for the whole interval from recovery point through shutdown. Compare authorized GitHub deliveries, PR head visits, CI and findings with local observations. Check provider usage, external receipts and callback deduplication against retained requests. A missing row can represent an effect already sent. **Keep affected paths off** until lost permits, replay protection and caps can be reconciled through a reviewed recovery. Do not infer a clean review, refund a reservation or redrive a command from absence.
- After owner and DBA sign-off, switch one runtime to the verified database with all optional work off. Keep the old primary fenced. Verify health, grants, alerts and backlog before [staged resumption](incidents.md#return-to-service). Record gaps and measured RPO and RTO. Securely retire drill copies and superseded data under the retention policy.

## Rollback

1. On failed health, schema drift, unexpected sends or lost controls, isolate traffic, stop writers and capture the current recovery point and incident timeline. Revert a bad configuration first if the schema and release are sound. Keep compromised credentials revoked.
2. Restore a previous verified JAR and compatible configuration on patched Java only if the schema, grants and all safety gates remain compatible. Old workers can ignore V38 emergency stops or earlier budget controls. Prove compatibility in isolation before starting any worker. A feature rollback normally disables that path while retaining its schema and journals.
3. If incompatible, keep the service isolated. Prefer a reviewed forward migration that preserves current evidence. When recovery is necessary restore the matching database and release into a new environment and follow every check above. Flyway has no automatic down migration here. Never attach an old writer to a newer schema to bypass validation, or promote a stale database because its health check passes.
