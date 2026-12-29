# Local PostgreSQL and migrations

Implements the database foundation for [issue #10](https://github.com/stevdrey/pr-review-orchestrator/issues/10), following ADRs [0001](../adr/0001-independent-modular-monolith.md), [0003](../adr/0003-durable-event-inbox-outbox.md) and [0005](../adr/0005-finding-state-and-head-sha.md). This document covers schema and startup infrastructure. Issue #12 adds [signed webhook metadata acceptance](../github/webhook-ingress.md); [durable dispatch infrastructure](durable-dispatch.md) is supplied by issue #13. Issue #15 adds [persistent PR review state and guards](review-state-machine.md). Live command adapters and budget gates remain separate increments.

## Start locally

Requirements: a [verified Java 27 JDK](../security/java-runtime.md), Docker Engine accessible to your user, and Docker Compose v2 or later. POSIX shell commands from the repository root:

```sh
cp .env.example .env
docker compose --env-file .env.example config --quiet
docker compose up -d --wait
set -a
. ./.env
set +a
./gradlew bootRun
```

Compose loads `.env` automatically. Spring Boot does not: export the trusted local file as above, or set the variables in your IDE/OS. On PowerShell, set `$env:DB_URL`, `$env:DB_USER` and `$env:DB_PASSWORD` to the local values and run `./gradlew.bat bootRun` after starting Compose.

| Setting | Local example | Purpose |
| --- | --- | --- |
| `DB_NAME` | `pr_review_orchestrator` | Compose database name |
| `DB_USER` | `orchestrator_dev` | Compose bootstrap user and application login |
| `DB_PASSWORD` | `local_dev_only` | Public, disposable development password |
| `DB_PORT` | `54329` | Host port, bound only on `127.0.0.1` |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:54329/pr_review_orchestrator` | Application JDBC URL |

Change `DB_PORT` in `.env` if occupied; sourcing the example derives the JDBC URL from it and `DB_NAME`. Without `.env`, Compose uses the same development defaults. The application has no credential fallback. Never copy these settings to a shared or production environment. `.env`, local data and backup directories are ignored by Git. Do not put real credentials or production data in fixtures or examples.

Compose and tests pin PostgreSQL 17.11 by image digest. `compose.yaml` is the single source: the Gradle test task reads its `image:` value and passes it to `DatabaseIntegrationTest`, failing if no digest-pinned postgres image is found. Upgrade the digest there and rerun migration tests. The `postgres-data` named volume persists across `docker compose down` and subsequent starts. PostgreSQL bootstrap variables initialize an empty volume only: changing the username, password or database name does not modify an existing database.

`curl http://localhost:8080/actuator/health` reports `UP` after successful database startup/migration. Connection details are hidden. A database outage makes aggregate health fail; this endpoint does not prove review readiness or GitHub access.

## Schema and guarantees

Flyway applies V1 through V38 on application startup. V2 adds optional event action/PR number columns and a partial unique scoped-payload index. V3 adds lease fencing tokens, a queue transition journal and a dead-letter view. V4 extends its stable-code allowlist for retryable authorization-authority outages. V5 adds the current-PR aggregate and atomic transition journal. V6 adds immutable review evidence snapshots and stable inline finding identities. V7 adds audited general-feedback dispositions. V8 adds permanent review request reservations and one-shot send permits. See [Codex request activation and recovery](codex-review-requests.md). V9 links accepted clean transitions to exact request/cycle/snapshot/provider/stage/SHA evidence and adds a database-assigned `review_evidence_snapshots.ingested_at` (NULL for pre-V9 rows). Development databases with a draft V9 checksum need the migration guidance in [review outcomes](review-outcomes.md). V10 adds durable, per-head [fix review candidates](fix-correlation.md). V11 adds `review_evidence_snapshots.observed_head_sha` for the head of the PR read. Earlier snapshots retain their single-SHA contract. V12 adds `findings.round_observed_at` and per-SHA review request epochs (`review_requests.head_epoch`, default 0 with unchanged keys). V13 adds an epoch association for deduplicating reservations reconciled to the currently journaled return. The original keys and receipts stay intact. V14 adds [CI status, permanent iteration slots and review progress fingerprints](ci-and-iteration-policy.md). V15 invalidates cached fingerprints and CI projections without current evidence and guards the CI projection against old lifecycle writers. V16 adds the [author notification outbox and send permits](author-notifications.md). V17 adds [sandbox budget limits and retained reservations](codex-review-requests.md#sandbox-budget-reservations). V18 adds the planned head epoch, the request-to-outbox link and authenticated Codex attempt references on clean transitions. V19 adds the [PR domain event outbox and delivery registry](domain-events.md) without replaying earlier transitions. V20 adds expiring [MCP tool grants](mcp-tools.md). V21 adds [repository review policy history and local operator grants](repository-review-policy.md). V22 adds the [provider usage ledger and hard caps](provider-usage-budget.md). V23 marks overage evidence rejected by reconciliation. V24 allows the ledger to retain reconciliation conflicts before they establish an overage. V25 adds direct review delivery references, metered budget denial records and [read-only observability views](review-observability.md). V26 adds a scoped trigger for [approved OpenAI deep review requests](openai-deep-review.md). V27 records the reviewed base SHA when a trusted completion supplies it. V28 adds the [finding publication permits and review receipts](finding-publication.md). V29 adds the [managed review branch operation journal](managed-review-branch.md). V30 records definitive publication rejection on the managed branch fence. V31 records definitive advance rejection on the exact advance fence. V32 attaches metadata-only [guidance provenance](repository-review-guidance.md) to deep-review send claims.

V33 through V36 cover [worker attempts and restricted operator access](fix-worker.md) and [tested repair proposals](ci-repair.md). V37 adds [read-only dashboard grants](operator-dashboard.md). V38 adds separate [owner grants and audited decisions](owner-controls.md). Grant current workers read access to `owner_review_switches` and finding readers access to `owner_inline_dispositions` before restarting them. Retain the journal when disabling the console.

| Table | Scope and purpose |
| --- | --- |
| `installations` | Stable installation/account IDs, lifecycle status and policy version |
| `installation_repositories` | Explicit repository membership; disabled by default |
| `review_cycles` | PR number, head SHA, provider/stage/iteration and cycle state |
| `pr_review_states` | One versioned current-head lifecycle aggregate per installation/repository/PR, with resume state and clean SHAs |
| `pr_review_transitions` | Scoped transition UUIDs, versions, actions, resulting head/state and timestamps; committed with the aggregate |
| `inbox_events` | Unique GitHub delivery key, payload digest/reference, correlation, verification timestamp, retry and lease metadata; no foreign keys |
| `review_evidence_snapshots` | Cycle-scoped idempotent observations with capture time and canonical fingerprint |
| `review_evidence_sources` | Immutable review/thread/comment provenance, source commit SHAs and body hashes |
| `finding_identities` | Stable scoped inline comment identities across review rounds |
| `findings` | Separate actionable findings with comment/review/thread provenance, per-source ordinal key, reviewed SHA and disposition evidence |
| `general_feedback_dispositions` | Scoped, revision/head-bound human decisions and proposed fix evidence |
| `review_round_progress` | Latest per-request finding fingerprint, its evidence source and whether the request caused a no-progress pause |
| `review_clean_evidence` | Exact request/cycle/snapshot/source/provider/stage/SHA provenance of accepted clean transitions |
| `review_requests` | Permanent scoped request keys and iteration slots, one-shot send state (including terminal `NOT_SENT` and head-unconfirmed receipts), authorized actor ID and optional numeric comment receipt |
| `sandbox_codex_budget_limits` | Global, installation and PR capacity and reserved units in the isolated sandbox |
| `sandbox_codex_budget_reservations` | One retained hold per sandbox review request key |
| `fix_review_candidates` | One remediation eligibility record per installation/repository/PR/head SHA, linked to the head-change transition |
| `outbox_commands` | Unique command key, cycle, expected SHA, provider, bounded retry and lease metadata |
| `queue_transitions` | Transactional work/correlation IDs, attempts, outcomes and sanitized error codes |
| `author_notifications` | State transition intents, bounded preflight attempts and recipient-specific send permits with optional GitHub comment receipts |
| `dashboard_viewer_grants` | Expiring read-only viewer credentials scoped to an installation and repository |
| `owner_grants` | Independent, revocable owner credentials scoped to one actor and repository pair |
| `owner_actions` | Command receipts, reasons, SHA, PR version, outcomes, approvals, finding decisions and review switch history |
| `audit_entries` | Scoped actor/action/outcome, correlation and evidence reference |
| `mcp_tool_sessions` | Operator-created, service-read-only MCP grants: SHA-256 token digest, verified actor ID, installation/repository/PR scope, expiry capped at 15 minutes, `revoked_at` and an optional single-command approval (tool, command UUID, full SHA, version) |

Ingress supplies server-generated UUID event/correlation IDs. Dispatch derives deterministic command keys from installation/repository/PR/SHA/stage/provider/type. Timestamps use `timestamptz`; a `BEFORE UPDATE` trigger maintains `updated_at` on installations, review cycles, PR review states and findings. SHA fields accept full lowercase 40- or 64-character hex commit IDs. Composite references bind findings and commands to a cycle's installation, repository and SHA. Audit records may be installation/repository-level, but cycle-specific records must include a matching repository and SHA. Inbox events have no foreign keys: a signature-verified delivery is durably recorded even when its installation or repository membership is not stored yet (for example `installation.created`, or a `pull_request` arriving before membership sync). Installation-level events may omit repository/SHA. The schema permits these unknown/lifecycle observations for future use, but the current issue #12 HTTP ingress accepts only already-authorized repository pairs and rejects installation lifecycle events. Inbox rows are not durable authority; workers must recheck installation/repository authorization before processing. Referencing foreign-key columns are indexed. No cascading deletes remove evidence implicitly.

A repeated Flyway migrate validates checksums and applies zero migrations once all current migrations are recorded; the DDL is intentionally not wrapped in `IF NOT EXISTS`, which could hide drift. Keep applied migrations immutable and add a new version after the latest migration. Baseline-on-migrate is off: an unexpected existing nonempty schema is not silently adopted. Flyway clean is disabled. Failed PostgreSQL transactional migrations roll back; investigate and correct the cause before retrying, rather than deleting history or disabling validation.

Delivery keys deduplicate transport retries; command keys are a separate side-effect identity. Several findings can share one source comment/review and have independent dispositions; `(review_cycle_id, source_provider, source_kind, source_id, source_ordinal)` is unique, so the same source finding cannot be duplicated in a round. Issue #16 updates its current occurrence projection for newer observations while retaining every metadata revision; see [review evidence](review-evidence.md). A resolved thread leaves a finding open. `VERIFIED_FIXED` requires an evidence commit different from the reviewed SHA, verification time, actor and reason. Evidence fields must be cleared when a finding leaves `VERIFIED_FIXED`, and an `OPEN` finding carries no disposition; these fields record evidence but cannot establish its correctness. A general issue comment/review cannot acquire a thread-resolution flag. Application policy must still validate dispositions, freeze policy/budget context, authorize every action and compare the expected SHA with current remote state.

The retry ceiling defaults to five storage attempts and is not a review-iteration or spending policy. `PROCESSING` rows must carry `locked_by` and `locked_until` (indexed for expired-lease recovery), and terminal statuses require `processed_at`/`completed_at`. The default-disabled [dispatcher](durable-dispatch.md) claims rows, increments attempts, fences owners, recovers expired leases and enforces reconciliation before approved side effects. Live command/planning adapters are not supplied. Likewise, these foreign keys are integrity constraints, not row-level tenant security or an authorization check. Full source, webhook payloads, tokens and review bodies are not stored here; the current ingress stores routing metadata and hashes only. Reference storage remains a deployment concern. Follow the [retention and deletion policy](../operations/retention.md) for the metadata and its dependencies.

## Verify

```sh
docker compose --env-file .env.example config --quiet
./gradlew test --tests '*DatabaseIntegrationTest'
./gradlew clean build
```

Tests start an empty, disposable PostgreSQL container on a random port, supply its credentials directly to Spring, and exercise migration re-runs, constraints and rollback. They do not read `.env` or touch the Compose database. Docker unavailable means a test failure; there is no in-memory database substitute or automatic skip. CI runs these tests through `build`.

## Stop, backup and rollback

Stop the application first. `docker compose down` stops the database without deleting the volume. For a local logical backup while the database is running:

```sh
mkdir -p .data
docker compose exec -T postgres sh -c 'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --format=custom' > .data/local.backup.dump
```

Keep backups private and verify restore before relying on them. Restore into a **new empty database** rather than over the migrated `DB_NAME` database (restoring over existing objects fails with `--exit-on-error`). With the application stopped:

```sh
docker compose exec -T postgres sh -c 'exec createdb -U "$POSTGRES_USER" restore_verification'
docker compose exec -T postgres sh -c 'exec pg_restore -U "$POSTGRES_USER" -d restore_verification --exit-on-error' < .data/local.backup.dump
```

Point the application at it by setting `DB_URL=jdbc:postgresql://127.0.0.1:${DB_PORT}/restore_verification` (or update `DB_NAME`/`DB_URL` in `.env` and re-export).

Restore the matching application revision and validate Flyway history before accepting writes. There is no automatic down migration. In a data-bearing environment, stop writers, preserve a verified backup and use a reviewed forward migration or restore into a new database. Reverting Java code alone does not undo schema changes. Do not use `repair`, baseline, or edits to V1 to conceal checksum failures.

For a deliberately disposable local reset only, the following deletes **all local database data** in this Compose project's volume:

```sh
docker compose down --volumes
docker compose up -d --wait
```

The next application start reapplies all current migrations. Never use this reset procedure against a shared or production database. For a shared environment use the [deployment](../operations/README.md) and [backup, restore and rollback](../operations/recovery.md) procedures. Operators provision infrastructure and enforce retention.

## Issue #10 implementation evidence

Verified locally on 2026-11-13 with Java 27, Docker Engine 29.9.3, Compose 5.7.1 and PostgreSQL 17.11:

- `docker compose config --quiet` and `docker compose --env-file .env.example config --quiet`: passed.
- `./gradlew test --tests '*DatabaseIntegrationTest'`: passed. After final schema review, `./gradlew clean build` passed with 10 tests, 0 failures and 0 skipped.
- `docker compose -p pro-issue10-verification --env-file .env.example up -d --wait`: healthy. With the example exported, both `./gradlew bootRun --args='--server.port=18081'` and the final `java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar --server.port=18081` started, applied V1 and returned `UP` from `curl --fail --silent http://localhost:18081/actuator/health`. Verification processes were stopped intentionally afterward.
- Using that isolated Compose project, a synthetic installation survived `down` followed by `up -d --wait`. The documented `pg_dump --format=custom`, `createdb restore_verification` and `pg_restore --exit-on-error` commands restored the record and successful V1 history into that new database. The final schema was used; verification containers, volume and backup were removed afterward.
- `env -u DB_URL -u DB_USER -u DB_PASSWORD timeout 20s java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar --server.port=18082`: exited 1 during datasource initialization, as expected without configuration.
- `git diff --check`: passed. Examples and fixtures contain public development values and synthetic metadata only; `.env` and `.data/local.backup.dump` remain ignored.

These checks do not establish production deployment/recovery readiness or webhook/worker behavior. GitHub Actions results must be checked separately on the PR's exact head commit.
