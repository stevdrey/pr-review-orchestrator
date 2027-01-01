# Architecture overview

**Target architecture:** the application bootstrap, [PostgreSQL/Flyway schema](../development/database.md), paired installation/repository authorization gate and opt-in [GitHub App authentication](../github/app-setup.md) exist. The [opt-in webhook ingress](../github/webhook-ingress.md) also exists: it verifies bounded raw bodies, authorizes installation/repository pairs and commits deduplicated routing metadata. [Durable dispatch infrastructure](../development/durable-dispatch.md) implements fenced claims, atomic inbox-to-outbox writes, retries and reconciliation gates. It requires approved planner/gateway adapters and is disabled by default. The [persistent PR review state machine](../development/review-state-machine.md) supplies internal guarded transitions, concurrent-update protection and SHA-bound evidence. [Internal inline evidence ingestion](../development/review-evidence.md) preserves reviews, threads and comment revisions with stable finding identities; it does not fetch live GitHub state. [General feedback and audited internal dispositions](../development/general-feedback.md) now enforce persisted clean-stage guards and revoke stale readiness. An [internal Codex request adapter](../development/codex-review-requests.md) now supplies durable deduplication and bounded user-comment HTTP transport, disabled until approved credential/capability/budget integrations exist. The internal [provider usage ledger](../development/provider-usage-budget.md) enforces shared quotas for metered adapters. Live billable provider dispatch and the other orchestration components below remain planned.

## Context

The application is an independent orchestration control plane for multiple repositories. It reacts to GitHub events, tracks the current review state and delegates optional analysis or fixing to adapter-backed workers. Initial consumers: Dokene and Monada Neuron. GitHub and GitHub Apps are first integration targets, not the domain model.

## Component diagram

```mermaid
flowchart TB
    GH[GitHub events and review API] --> IN[Webhook ingress: verify signature / installation]
    IN --> DB[(PostgreSQL: inbox, state, findings, outbox, cost ledger)]
    DB --> WRK[Event dispatcher / state machine]
    WRK --> POL[Deterministic policy gate]
    POL --> GHAD[GitHub App adapter]
    POL --> REV[Review provider adapters: Codex, OpenAI, Claude]
    POL --> FIX[Optional isolated fix worker]
    WRK --> OUT[Notification / MCP event outbox]
    OUT --> DOT[Dot / Work / supported subscribers]
    OUT --> MAIL[Email delivery]
    GHAD --> GH
```

## Modules (logical packages, names provisional)

- `domain`: `PullRequestIdentity`, `ReviewCycle`, `Finding`, `PolicyDecision`, `BudgetReservation`, invariant-rich state transitions.
- `application`: ingest event, reconcile PR state, request review, handle findings, schedule retry, notify author; transaction boundaries.
- `ports`: `PullRequestRepository`, `ReviewProvider`, `GitHubIdentityProvider`, `BudgetLedger`, `NotificationPublisher`, `EventPublisher`, `Clock`.
- `adapters/github`: signed webhook controller, GitHub App auth, REST/GraphQL clients, review/thread correlation.
- `adapters/persistence`: PostgreSQL, Flyway, transactional inbox/outbox.
- `adapters/ai`: optional OpenAI and Claude review decision adapters.
- [Versioned review skills](../development/review-skills.md) use the `SkillRegistry` and `SkillCapabilityProbe` ports. The domain resolves a pinned revision for a review and runtime under [ADR 0017](../adr/0017-versioned-review-skills.md). Discovery and provider adapters remain pending.
- `adapters/mcp`: opt-in [MCP tools](../development/mcp-tools.md) for scoped inspection and local pause.
- `worker`: async dispatcher and an [opt-in offline fix runner](../development/fix-worker.md) with [scoped database operator and recovery roles](../adr/0013-fix-worker-database-roles.md). The [CI repair command](../development/ci-repair.md) uses the runner's isolation for baseline reproduction, patch generation and independent verification.
- `adapters/dashboard`: private, opt-in [operator dashboard](../development/operator-dashboard.md). The `OperatorDashboard` port returns an authorized PostgreSQL snapshot under [ADR 0015](../adr/0015-operator-dashboard.md).
- `OwnerControls` coordinates a separate [owner console](../development/owner-controls.md) through `OwnerControlStore` and `PullRequestHead`. [ADR 0016](../adr/0016-owner-controls.md) binds approvals and dispositions to a PR version and fences the repository emergency stop with the existing policy lock.
- `observability`: trace, structured audit metadata, provider latency/cost metrics.

## Consistency and idempotency

Acknowledge GitHub after persisting a validated delivery; process asynchronously. Distinguish `deliveryId` (transport retry), `eventId` (domain event), and `commandKey` (side-effect dedupe: installation/repo/PR/head SHA/stage/provider). Reconcile current head SHA before any GitHub write. A later PR update invalidates stale clean verdicts.

Use outbox patterns for external side effects, at-least-once retries, dedupe at command boundary and dead-letter/poison event visibility. Do not claim end-to-end exactly-once behavior over GitHub APIs.

The [repository review policy](../development/repository-review-policy.md) scopes immutable versions to an installation and repository. Review commands and reservations pin the version that admitted them. The active version can stop pending effects, and a local operator changes policy through a version-checked, audited command.

The [managed review branch pilot](../development/managed-review-branch.md) coordinates native review publication and fast-forward updates to one protected same-repository source ref. Both actions acquire the same durable ref permit. The GitHub ruleset limits direct writes to the dedicated App, and an ambiguous outcome retains the permit for reconciliation.

## Isolation

Installation/repository boundaries are explicit. Scope tokens by action; never store personal access tokens as plaintext or expose them to AI workers. Deep-review guidance is read from the destination repository at the exact base SHA. Fixed provider instructions and deterministic Java gates take precedence over repository text. See [ADR 0011](../adr/0011-repository-review-guidance.md). Any future multi-tenant SaaS model must specify isolation in a new ADR before implementation.

## Further reading

[Deployment topology and release gates](../operations/README.md) · [Recovery after data loss](../operations/recovery.md) · [Incident response](../operations/incidents.md)

[Review lifecycle](review-lifecycle.md) · [Domain model](domain-model.md) · [Integration contracts](integration-contracts.md) · [Threat model](../security/threat-model.md) · [ADRs](../adr/README.md)

The [PR #35 sandbox authorization](../adr/0007-one-shot-sandbox-codex-authorization.md) covers one isolated invocation of the existing Codex adapters. It expires with that invocation or a change to the authorized head.
