# Architecture Decision Records

ADRs capture persistent architectural intent. **Accepted** means the decision is accepted for implementation, **not** that any runtime feature is shipped.

| ADR | Decision | Status |
| --- | --- | --- |
| [0001](0001-independent-modular-monolith.md) | Independent modular monolith and ports/adapters | Accepted |
| [0002](0002-github-app-webhook-trust.md) | GitHub App and verified webhooks | Accepted |
| [0003](0003-durable-event-inbox-outbox.md) | Durable inbox/outbox and idempotency | Accepted |
| [0004](0004-deterministic-policy-and-budget-gates.md) | Hard policy, budget and iteration gates | Accepted |
| [0005](0005-finding-state-and-head-sha.md) | Findings and head-SHA-specific verdicts | Accepted |
| [0006](0006-provider-neutral-agents-and-events.md) | Optional adapters for review providers and MCP events | Accepted |
| [0007](0007-one-shot-sandbox-codex-authorization.md) | One authorized Codex request in the PR #35 sandbox | Accepted. Authorization consumed. |
| [0008](0008-scoped-mcp-tools.md) | Scoped MCP tool sessions and local command approval | Accepted for private deployments. |
| [0009](0009-versioned-repository-review-policy.md) | Versioned repository review policy and local operator controls | Accepted for the local operator boundary. |
| [0010](0010-managed-review-branch.md) | Managed review branch and durable head-change exclusion | Accepted for the isolated pilot. |
| [0011](0011-repository-review-guidance.md) | Base-pinned repository review guidance and egress approval | Accepted for opt-in deep review. |
| [0012](0012-ephemeral-fix-worker.md) | Disposable offline worker for approved fix proposals | Accepted for the local operator path. |
| [0013](0013-fix-worker-database-roles.md) | Scoped database operator and recovery functions for the fix worker | Accepted for the local operator path. |
| [0014](0014-verified-ci-repair-proposals.md) | Current-head CI diagnosis and independent offline patch verification | Accepted for the local operator path. |
| [0015](0015-operator-dashboard.md) | Repository-scoped read-only web dashboard | Accepted for private deployments. |
| [0016](0016-owner-controls.md) | Scoped owner decisions, temporary approvals and review stops | Accepted for private deployments. |
| [0017](0017-versioned-review-skills.md) | Versioned review skills and scoped runtime capabilities | Accepted for internal Java contracts. |

## Writing a new ADR

Filename: `NNNN-short-description.md`; sections: **Status**, **Context**, **Decision**, **Consequences**, **Alternatives**, **Verification**. Changing an accepted decision requires a successor ADR linking the superseded one. ADRs are implementation commitments; revise the roadmap/issues when the underlying decision changes.
