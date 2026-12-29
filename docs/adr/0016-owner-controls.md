# ADR 0016 — Scoped owner decisions and emergency review stops

**Status** Accepted for the opt-in private route in [issue #39](https://github.com/stevdrey/pr-review-orchestrator/issues/39).

## Context

The [dashboard](0015-operator-dashboard.md) grants visibility. Releasing a human hold or dismissing feedback can change what automation may do next. A repository owner needs to stop review sends even during a GitHub outage. The [policy operator](0009-versioned-repository-review-policy.md) can independently hold the repository.

## Decision

Use a separate private owner route and a short-lived credential for one verified actor, installation and repository. Keep viewer, MCP and policy grants independent. Sign each form for the authenticated identity, PR, command UUID, head, version, operation and target. Require an explicit reason. Limit the command set to local decisions and exclude provider dispatch, clean verdicts, verified fixes, GitHub approvals and merges.

Check the live installation, deployment allowlist, owner grant, local SHA and version for every new action. Pause, stop, release of the stop and approval revocation can proceed against the reconciled local head. A repository-wide release must not depend on one PR being open or on GitHub being configured, or a stop could become permanent. Release restores no PR state, and each worker still runs its own checks before an external effect. For all other actions, authenticate before a bounded GitHub read and repeat local checks after it. Require a matching open, unlocked, non-draft PR. Reuse the existing lifecycle and evidence gates. A temporary approval permits one resume within five minutes on the same grant and head version.

Use one PostgreSQL transaction for the decision, its audit record and any resulting state changes. The journal also determines the current emergency stop for the pair. Switch changes take the policy writer lock after the PR lock. Readers combine the stop with live policy under the shared lock through the send. Fix and CI repair reservations check it under the same lock. Switch changes use a longer deadline than the sends they wait for. The page reads without these locks because every decision rechecks its signed target. A release must target the latest stop and preserves independent holds. A new switch decision invalidates outstanding resume approvals.

## Consequences

The GitHub App needs only a repository-scoped pull request read for fresh observations. There is no model input, new provider entitlement or budget exception. GitHub can change after a read. Workers retain their own authorization and freshness checks. An in-flight send can delay a stop. Reasons are sensitive owner-visible data and the journal must survive restarts, deployment changes and credential revocation.

## Alternatives

Sharing viewer credentials would expand existing grants. Reusing the policy CLI login would delegate policy editing to the web service. A process-local flag would be lost on restart and would miss other workers. Treating a dismissal as a verified fix would lose the distinction between a human decision and code evidence.

## Verification

Exercise authorization, cross-site submission, stale observations, approval expiry and cancellation, conflicting replays, audit failure, finding edits, held sends and independent policy holds. See the [runbook and evidence](../development/owner-controls.md).
