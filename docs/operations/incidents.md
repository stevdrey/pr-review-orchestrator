# Provider outages and poison events

**Unverified in staging and production.** Use this procedure with the [deployment runbook](README.md). Start a private incident record with an accountable responder, UTC start, release SHA, affected installation/repository pairs, PRs, head SHAs, stable error codes and correlation IDs. Record containment, approvals and outcomes there. Exclude credentials, payloads, prompts, source, SQL parameters and raw logs.

## Contain the failure

1. Check private health, database connectivity and the [observer dashboard](../development/review-observability.md). Compare failing scopes, adapters, queue age and provider status. A failed monitor query leaves health unknown. Escalate suspected credential misuse immediately to the security owner and follow [revocation](credentials.md). For database loss or inconsistent history, stop writers and follow [recovery](recovery.md).
2. For repeated failures, uncertain writes or unexplained spend, stop new affected work. An authorized owner can **Stop repository reviews** even during a GitHub outage. Verify the [committed switch](../development/owner-controls.md) for each scope. A send inside the lock can finish first. A [policy operator](../development/repository-review-policy.md) can also park pending review commands. Record pre-existing holds. If controls are unavailable or the scope is unclear, stop all affected processes and restrict egress at the deployment boundary.
3. For a sustained outage, stop affected launchers and disable the relevant switches below on **every replica** before restart. Verify claims and outbound attempts cease. The repository stop alone leaves notifications, subscriber delivery and running jobs independent. For active fixes and CI repairs, use the [worker kill switch and cleanup checks](../development/fix-worker.md#budgets-kill-switch-and-recovery).

| Affected path | Set to false under `orchestrator.` |
| --- | --- |
| Inbox and command ticks | `dispatch.enabled` and the Codex switches below if planned dispatch is configured |
| Codex | `codex.enabled`, `sandbox-ci.codex-dispatch-enabled`, `codex.sandbox.one-shot-enabled` |
| OpenAI Responses | `openai-deep-review.enabled` |
| GitHub review publication and managed writer | `finding-publication.enabled` |
| Author comments | `notifications.enabled` |
| Signed callbacks | `domain-events.delivery-enabled` |

For a GitHub-wide outage also disable `orchestrator.github.enabled` together with its dependent paths. Stop dispatch and any separate launchers first. The [sandbox reader](../../src/main/java/io/github/stevdrey/prrevieworchestrator/config/DurableDispatchConfiguration.java) can use the mounted App key independently. Owner actions requiring a fresh GitHub observation stay unavailable. Local emergency stops can still be applied on a tracked PR.

Keep [signed ingress](../github/webhook-ingress.md) running only while signature verification, authorization, durable commits and backlog capacity are healthy. If closed, record the delivery gap. Inspect GitHub delivery history and reconcile missed changes against authoritative PR state before resuming. Never acknowledge a failed commit at the proxy.

Treat timeouts, rate limits and server errors as potential outages. Check the provider's recovery guidance and wait out any stated retry interval. Investigate permission denials against [credentials and scopes](credentials.md). Keep denied paths closed. Let each adapter enforce its own retry ceiling without manual retries or provider substitution.

## Investigate a poison event

Run the following from the repository root with the deployment-wide read-only [observer login](../development/review-observability.md#open-the-dashboard).

```sh
psql -X service=pr-review-observer -f docs/development/review-observability-dashboard.sql
```

The summary shows the latest 50 alerts. Check the [full alert feed](../development/review-observability.md#monitor-alerts) for older or undated records. Track each `POISON_EVENT` by `alert_key`. A trusted database operator can inspect the underlying journals separately.

| Key prefix | Investigation |
| --- | --- |
| `inbox:` | Match the UUID against [queue dead letters and transitions](../development/durable-dispatch.md#operator-visibility-and-recovery). Check route, live membership, planner version and retry history. Keep invalid or unauthorized events terminal. Reconcile missing PR or SHA metadata from authorized reads. |
| `command:` | Trace the command UUID, correlation ID, SHA, policy version and any request receipt through [review actions and attempts](../development/review-observability.md#trace-a-review). Have a database operator verify the original `outbox_commands.command_key` and earlier attempts even after lease exhaustion or authorization loss. |
| `subscription:` | Match both subscription and event UUIDs to [delivery status](../development/domain-events.md#revoke-and-inspect). Check revocation, destination binding, key provisioning and the receiver's durable deduplication record. A lost receipt can follow successful processing. |

**Leave `DEAD` rows terminal.** There is no general redrive command. Preserve leases, counters, fingerprints, permits, holds and journals. Never reset rows, change IDs or fabricate deliveries. A duplicate signed webhook returns the original correlation without scheduling new work. Fix the cause, verify a healthy independent item can proceed and hand any missed action to the repository owner for explicit review.

## Reconcile before resuming

- **Generic commands.** Follow the [dispatcher evidence rules](../development/durable-dispatch.md#activation-and-adapter-boundary). A confirmed effect belongs to its original key and SHA. An unknown effect stays uncertain even across a head change. For nonterminal items only, authoritative absence permits stale cancellation or a gated attempt by the existing worker. An empty remote search proves nothing.
- **GitHub writes.** Preserve ambiguous `ATTEMPTED` permits for [planned Codex requests](../development/synchronize-review-planning.md#opt-in-dispatch-to-codex) and [author notifications](../development/author-notifications.md#delivery-and-recovery). Check exact actor, PR, receipt ID and revision. Follow [managed branch recovery](../development/managed-review-branch.md#recovery-and-rollout) for blocked publications or advances. Keep proxy retries for writes disabled. A comment receipt cannot establish provider completion or the reviewed SHA.
- **Usage.** Check unresolved attempts across admission days. Match provider evidence to the original invocation and ordinal using [budget reconciliation](../development/provider-usage-budget.md#admission-and-reconciliation). Keep unknown charges reserved. Escalate conflicting reports or `ACCOUNTING_HOLD` to the budget owner. Never raise caps to work around an outage.

Keep unqualified integrations disabled. [Codex](../development/codex-review-requests.md) per-request billing and authenticated native completion remain unverified. [OpenAI](../development/openai-deep-review.md#accounting-and-failure-handling) delayed receipt recovery and live billing require independent evidence. Neither the [Claude spike](../spikes/issue-32-claude-code-review.md) nor [Work/Dot testing](../development/domain-events.md#provider-capabilities) provides production failover. Escalate to human review without declaring clean, dismissing findings or merging.

## Return to service

1. Verify the fix in isolation. Check an approved read-only probe, current authorization, exact head and visit, CI, inline and general feedback, approvals, policy versions, iteration limits and remaining budget. Keep unresolved scopes isolated. If a shared worker cannot isolate them, leave it stopped.
2. Inspect the entire eligible backlog before enabling a worker. It can claim multiple items immediately. Restore one approved path at a time, release only the incident's own stops through the original controls and retain independent holds. Verify the first eligible item against the original key, receipts, transition and spend.
3. Watch backlog age, new alert keys, unresolved usage and duplicate effects through the retry window. Stop again on recurrence. Close the incident with observed impact, recovery time, residual holds and a named owner for each unresolved item. Historical poison alerts can remain visible after recovery.
