# ADR 0015 — Repository-scoped operator dashboard

**Status** Accepted for the opt-in private deployment in [issue #38](https://github.com/stevdrey/pr-review-orchestrator/issues/38).

## Context

The [SQL observer](../development/review-observability.md) can inspect an entire deployment. An operator may have access to one repository or to the same repository under just one installation. PR numbers repeat, and the budget engine can enforce a quota across installations.

## Decision

Expose a read-only, server-rendered dashboard through an explicit deployment switch. Authenticate a numeric actor and an independent high-entropy password via HTTP Basic over private HTTPS. A trusted administrator provisions a short-lived viewer grant per installation and repository. Store only the digest. Filter every choice and every read through these grants, deployment configuration and active database membership.

Use a bounded repeatable-read transaction. Lock grants and membership through commit, then check the wall clock before leaving the transaction. Use one selected pair for all data. Share the effective finding projection with MCP and the existing usage and alert views with SQL monitoring. Render numeric IDs, validated SHAs, constrained statuses, timestamps and aggregates. Keep commands, provider labels and free-form evidence outside the page.

## Consequences

Refreshes require no idempotency key and trigger no GitHub actions, provider calls or charges. There are no new GitHub permissions. The operator owns identity verification, revocation and private ingress. Browsers can retain credentials and displayed metadata. Revocation blocks future reads and cannot retract an already viewed page. Locks can briefly delay revocation. A snapshot reflects committed local observations and can lag GitHub.

## Alternatives

The deployment-wide SQL role exposes other repositories. Expanding a PR-specific MCP approval to repository visibility would change its authority. A separate identity provider and automatic access synchronization require a verified deployment integration.

## Verification

Exercise disabled routing, credential and role rejection, expiry during a lock wait, cross-installation filtering, redaction, concurrent state and cost updates, and unavailable accounting. See the [operator guide](../development/operator-dashboard.md) for provisioning, evidence and rollback.
