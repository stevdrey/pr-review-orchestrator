# Roadmap

**Status:** Initial implementation. The Java service bootstrap, PostgreSQL/Flyway schema and opt-in GitHub App authentication/installation authorization are present, with a local Compose database and integration tests. [App registration and rotation](github/app-setup.md) have an operator runbook; [live development registration and scoped-token verification](github/issue-11-registration-evidence.md) are recorded separately from local tests, with remote invalidation limitations. Issue #12 adds opt-in signed webhook ingress with authorized, deduplicated metadata acceptance; [configuration, routes and limits](github/webhook-ingress.md) are documented. Issue #13 adds [durable dispatch infrastructure](development/durable-dispatch.md): transactional command deduplication, fenced leases, bounded retries, SHA/remote-outcome reconciliation gates and dead-letter/correlation visibility. Ticks remain disabled until approved event-planning and command adapters exist; live review orchestration remains planned. Issue trackers are the source of truth for implementation.

Issue #15 implements the [internal persistent PR review state machine](development/review-state-machine.md): explicit guards, per-PR optimistic versions, transactional transition deduplication, pause/resume and clean-evidence invalidation on every head change. It does not enable live planning, provider reviews, budget accounting or notifications. Finding normalization is implemented separately by issue #16.

Issue #16 implements [GitHub review/thread snapshot normalization and durable ingestion](development/review-evidence.md), including immutable provenance metadata, explicit severity and stable inline candidate identities across review rounds. Issue #23 adds opt-in [durable reconciliation for one pinned sandbox PR](development/review-evidence.md#durable-sandbox-worker) and an [internal sandbox verifier](development/fix-correlation.md#verify-an-inline-fix-in-the-sandbox) for an independently checked correction. Resolution is retained as a signal. Production review orchestration remains pending.

Issue #17 adds [internal general-feedback tracking and audited dispositions](development/general-feedback.md): complete issue-comment/review-body capture, stable local IDs, conservative human escalation, commit-bearing fix claims and deterministic blocking of clean-stage transitions. New pending feedback revokes existing readiness, including while paused. Live author authentication/action endpoints, verified-fix processing and semantic prose classification remain future integrations.

Issue #18 implements the [internal Codex user-comment request adapter](development/codex-review-requests.md): scoped persistent deduplication, one-shot send permits, comment/bot loop filtering, actor/PR/SHA checks and a lifetime request ceiling. It remains disabled by default. Approved user OAuth and capability/accounting/budget implementations are required and are not supplied; issue #42's accepted limitation does not enable dispatch. Live provider acceptance and event-to-request integration remain unverified.

## Milestones

Issue #19 adds [internal conservative review-outcome classification](development/review-outcomes.md) and version-bound clean-stage recording. Unknown/ambiguous results cannot create clean transitions; completed structured results require exact PR/request/cycle/provider/stage/SHA correlation and no pending feedback. The live Codex completion contract, authoritative input gathering and event integration remain unverified; the request adapter stays disabled by default.

Issue #20 adds [internal fix correlation](development/fix-correlation.md). After a quiet period, authoritative changes to the current head can yield one durable re-review candidate for retained findings with the required dispositions.

Issue #21 adds [internal CI reconciliation and automatic review limits](development/ci-and-iteration-policy.md). Re-review and readiness depend on current-head CI, and exhausted iteration slots or repeated identical findings require human intervention.

Issue #22 adds [opt-in GitHub author notifications](development/author-notifications.md) on ready-for-human and action-required transitions, with a durable send permit per state, recipient and head SHA.

Issue #23 adds [local sandbox feedback-loop acceptance coverage and live prerequisites](architecture/testing-strategy.md#end-to-end-acceptance), including replay protection, current-SHA review and CI evidence, bounded stops and one author notice.

Issue #72 adds [durable sandbox re-review planning](development/synchronize-review-planning.md) from signed synchronize and CI deliveries, using authoritative PR reads, quiet-period coalescing and a deduplicated outbox intent for the eligible head.

Issue #74 connects [planned sandbox intents to the Codex request adapter](development/synchronize-review-planning.md#opt-in-dispatch-to-codex) and adds [exact terminal-attempt correlation](development/review-outcomes.md#authenticated-codex-completion) for an approved source. Local tests use a loopback GitHub and a signed completion fixture. Live dispatch stays disabled by default, and native completion for the exact request remains unverified.

Issue #26 adds [private MCP tools](development/mcp-tools.md) for redacted PR status and findings, plus an audited local pause under a scoped, expiring command grant. Native review dispatch and Work/Dot compatibility for this endpoint remain pending.

Issue #27 adds [versioned repository review policy and local operator controls](development/repository-review-policy.md). Review requests default to disabled for unconfigured repositories. An authorized operator can publish, pause and resume policy while existing commands retain their original version.

Issue #28 adds [provider usage accounting and daily hard caps](development/provider-usage-budget.md). A shared PostgreSQL budget reserves tokens and USD before each metered attempt, records partial or terminal usage, and fences replays. Live provider accounting and Codex billing attribution still require verified adapter capabilities.

Issue #29's [Decisions routing spike](spikes/issue-29-decisions-routing.md) compares the rule-only baseline with 22 live Decisions calls on synthetic fixtures. It records the confusion matrices, latency and reconciled provider cost. A missed human escalation supports keeping production routing deterministic.

Issue #30 adds a private [review observability dashboard and operator alert feed](development/review-observability.md). Operators can investigate review actions by delivery and exact SHA, inspect usage and failure evidence, and monitor dead letters, budget denials and overdue reviews.

Issue #31 adds an opt-in [OpenAI Responses adapter](development/openai-deep-review.md) with SHA-bound structured findings, baseline and policy gates, and shared provider metering. Live input acquisition, result ingestion and provider billing verification require deployment integrations.

Issue #32 evaluates [Claude Code as an independent review provider](spikes/issue-32-claude-code-review.md). Offline replay validates inline and general finding evidence. Production integration is deferred pending verified isolation, live evidence quality and bounded usage.

Issue #33 adds [opt-in GitHub finding publication](development/finding-publication.md), with changed-line verification, general feedback and replay protection. The [managed source-branch pilot](development/managed-review-branch.md) coordinates head updates with native review submission. The isolated GitHub pilot verified the exclusive writer, native review and duplicate suppression.

Issue #34 adds [base-pinned repository review guidance](development/repository-review-guidance.md) for OpenAI Responses deep review, including deterministic skill selection, redaction, scoped egress approval and durable provenance.

Issue #35 adds an [opt-in isolated fix worker](development/fix-worker.md) for one operator-approved PR archive and an offline patch proposal. The worker has container resource limits, a kill switch and durable admission and audit. Automated CI diagnosis and patch approval remain separate.

Issue #36 adds [tested CI repair proposals](development/ci-repair.md) for an operator-approved workflow failure at the current head. Repeated failure fingerprints pause the PR. Verified proposals are available for human review.

Issue #37 adds [auto-fix abuse and concurrency tests](architecture/testing-strategy.md#auto-fix-abuse-cases-and-loop-termination), restricts the verifier recipe environment and provides a [human handoff report](development/ci-repair.md#human-handoff) for local CI repair attempts.

Issue #38 adds a [read-only operator web dashboard](development/operator-dashboard.md). Short-lived viewer grants limit installation and repository filters, current PR state, retained findings, daily metered usage and alerts to approved pairs. The route defaults to disabled.

Issue #39 adds [private owner controls](development/owner-controls.md) for PR pauses, single-use resume approvals, finding decisions and a repository emergency stop. Each command checks the current SHA and PR version and records its actor, reason and outcome. The route requires separate activation and owner grants.

[Issue #40](https://github.com/stevdrey/pr-review-orchestrator/issues/40) adds [operator runbooks](operations/README.md) for deployment, credential rotation, backup and rollback, provider outages and data retention. [Recovery drills](operations/verification.md) cover PostgreSQL restore, simulated token revocation and poison events. Staging and production qualification remain open.

[Issue #55](https://github.com/stevdrey/pr-review-orchestrator/issues/55) defines the [review skill registry and exact version resolution](development/review-skills.md) under [ADR 0017](adr/0017-versioned-review-skills.md). The model shares the ID rules from #34. Native attachment and execution remain disabled.

Issue #71 requires a [patched Java 27 runtime](security/java-runtime.md) for Gradle, the packaged service and operator commands. CI pins the Zulu build and verifies PostgreSQL test execution.

| Phase | Priority | Outcome | Exit condition |
| --- | --- | --- | --- |
| [EPIC 1](https://github.com/stevdrey/pr-review-orchestrator/issues/1) — Foundations & GitHub App | P0 | Java 27 / Spring Boot skeleton, Postgres/Flyway, verified GitHub webhooks, durable event inbox | Replay and unauthorized events do not cause duplicate/unauthorized actions |
| [EPIC 2](https://github.com/stevdrey/pr-review-orchestrator/issues/2) — Reviews & findings | P0 | Codex trigger spike, review/comment normalization, PR state machine | Inline and general findings tracked against current head SHA |
| [EPIC 3](https://github.com/stevdrey/pr-review-orchestrator/issues/3) — Feedback loop & notifications | P0 | Push / CI / resolution correlation, bounded retries, author notifications | Deterministic end-to-end review/repair/clean-review loop demonstrated |
| [EPIC 4](https://github.com/stevdrey/pr-review-orchestrator/issues/4) — MCP & Dot event bridge | P1 | Optional MCP tools, subscription-based event delivery and provider-neutral callbacks | Verified with a supported client; no polling dependency |
| [EPIC 5](https://github.com/stevdrey/pr-review-orchestrator/issues/5) — Policy, budgets & metrics | P1 | Per-installation rules, API usage accounting, quotas, audit and observability | Reliable per-PR and global budget enforcement and operator controls |
| [EPIC 6](https://github.com/stevdrey/pr-review-orchestrator/issues/6) — Deep review providers | P1 | Strong-model OpenAI review, optional Claude review, reusable skills | Validated prompts, normalized findings, error/fallback handling |
| [EPIC 7](https://github.com/stevdrey/pr-review-orchestrator/issues/7) — Sandboxed auto-fix | P2 | CI diagnosis, isolated workers, patches/tests, approval gates | No unreviewed privileges or runaway repair loops |
| [EPIC 8](https://github.com/stevdrey/pr-review-orchestrator/issues/8) — Operator UI & operations | P2 | Admin console, alerts, deployment, audit and retention controls | Maintainable, inspectable service with documented runbooks |
| [EPIC 9](https://github.com/stevdrey/pr-review-orchestrator/issues/53) — Dynamic review skills | P1 | Trusted discovery, policy selection and provider-specific attachment | Reproducible versions, isolated execution and audited outcomes across supported runtimes |

**Priority vocabulary** uses P0 for the MVP, P1 for the next increment and P2 for later work. Phases 1–3 run in sequence. Phases 4–6 build on them. Phase 7 requires 2, 3 and 5. Phase 8 can evolve incrementally. Phase 9 builds on 2, 5 and 6.

## MVP vertical slice (first release candidate)

1. Verify a signed GitHub webhook and authorize installation/repository.
2. Persist event and process it idempotently.
3. Trigger a Codex review for a reviewable PR after explicit owner-token/identity validation.
4. Ingest inline threads **and general comments**, preserve provenance and commit SHA.
5. On a fix push, wait for policy gates and re-request review without unbounded loops.
6. If CI and both review stages are clear for the latest SHA, notify the author for human consideration.
7. Demonstrate negative-path tests (replay, tampered signature, stale SHA, provider timeout, budget exhaustion).

## Architecture spikes (must precede assumptions)

- Confirm whether a GitHub App user access token can request Codex in the **desired account and subscription billing context**; fallback to supported automatic reviews or a different review provider.
- [Issue #42 accounting investigation](spikes/issue-42-review-accounting.md) concluded with an owner-accepted limitation: +4 review activity and +1 finding correlate with four observed manual runs and one P2, while individual financial attribution remains unverified. Closure does not waive accounting or budget prerequisites; keep Codex dispatch disabled until they are verified.
- Verify GitHub review-thread state event semantics and API permission boundaries.
- [Issue #24](spikes/issue-24-mcp-events.md) verifies the synthetic MCP Events subscription, delivery and unsubscribe in Work web and Dot through a private tunnel. [Issue #25](development/domain-events.md) adds the durable local outbox and opt-in signed webhooks. The production Work and Dot bridge remains pending.
- Validate OpenAI model names, pricing and any API credits with the actual account and live pricing before establishing production quotas.
- Decide how general comments are linked to tracked findings when the provider cannot produce a structured finding identifier.

## Definition of done

Every phase delivers documented behavior, secured boundaries, tests with real outcomes, updated ADRs, and verified operator visibility. A prototype or accepted ADR does not itself mean a feature is implemented.
