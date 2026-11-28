# ADR 0004: Deterministic policy before AI decisions, with hard budgets

**Status:** Accepted (internal CI, iteration, no-progress and metered budget gates implemented; live provider accounting pending)
**Date:** 2026-11-13

## Context

Autonomous review and fix loops can generate runaway model/API charges and unsafe side effects.

## Decision

Use explicit Java policy gates for authorization, current head SHA, CI requirements, unresolved findings, no-progress detection, allowed actions, quotas and human approval. Initial **proposal**: maximum six automatic review iterations per PR, configurable before deployment. Reserve budget before billable operations and reconcile measured usage afterward; enforce per-PR/per-installation/global limits. Optional AI-based Decisions classification is advisory and cannot override the gate.

## Consequences

Deterministic and testable safety; slightly less flexible than unconstrained agent autonomy. Model/API pricing, organization credits and entitlement must be verified per environment, not hardcoded.

## Alternatives

Let model decide all actions: vulnerable to prompt injection, unpredictable cost. Cron and fixed retry counts without persistence: duplicate charges and poor observability.

## Verification

Race tests on budget reservations; hard-cap bypass attempts; no-progress stop; model requesting forbidden action; missing usage metadata must fail closed or pause.

Issue #21 implements [current-head CI and bounded review policy](../development/ci-and-iteration-policy.md). The persisted cap counts reservations across all stages and providers. Identical findings in consecutive authenticated rounds for a provider and stage pause the PR. Financial approval and accounting remain separate gates.

Issue #27 implements [scoped versioned review policy and operator holds](0009-versioned-repository-review-policy.md). Repository policy can narrow review eligibility independently of provider and budget authority.

Issue #28 implements [provider-neutral budget admission and usage reconciliation](../development/provider-usage-budget.md). All metered adapters sharing a database draw from the same daily token and USD caps. PostgreSQL serializes admission and settlement, and the ledger retains a hold for an uncertain attempt. An observation above a verified dispatch bound records the measured amount and stops all subsequent admissions pending investigation.
