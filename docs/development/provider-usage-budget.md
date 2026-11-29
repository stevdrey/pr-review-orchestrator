# Provider usage accounting and hard caps

[Issue #28](https://github.com/stevdrey/pr-review-orchestrator/issues/28) adds the internal `MeteredProviderCalls` service and the `ProviderBudget` accounting port. Each physical attempt pins a logical invocation ID, attempt number, installation, repository, PR, exact SHA, provider, model, billing account label and effective pricing date. V22 starts with all caps at zero.

## Admission and reconciliation

- Supply trusted, enforceable maximums for total tokens and cost in integer USD millionths. Include all billable categories in the monetary bound and round up when converting provider amounts. Apply the provider limits to the actual request. Confirm account, model, current pricing, metering and the correlation mechanism before admitting work.
- Wrap one bounded provider call with `MeteredProviderCalls.dispatch`. The budget requires an allowlisted, active installation/repository pair. The adapter still checks live approval, repository policy, provider capability and the authoritative PR SHA at the side-effect boundary. Disable automatic transport retries that could make multiple billable calls for one attempt.
- Admission commits the full token and USD holds before the callback runs. A duplicate of a settled attempt returns an empty result. A duplicate of an attempt without a terminal report fails with `OUTCOME_UNKNOWN`, so the caller reconciles it instead of treating the work as done. Reusing the key with different attribution or bounds fails. Persist the invocation ID in the caller's durable work and use the exact attempt identity to reconcile the provider response. A successful or failed terminal report is a metering result. The caller owns any review outcome or lifecycle transition.
- Each observed timeout, provider error or partial receipt uses a stable local report ID, an enumerated outcome and reason, and any authenticated cumulative input tokens, output tokens and USD cost. A report replay is idempotent. Partial reports may arrive out of order. The ledger records the report as received and retains the highest observed value in each dimension. A stale partial report that arrives after the terminal report is recorded without changing balances when it does not exceed the settled values. Terminal success or failure requires all three measurements at or above the known values. Report `NOT_SENT` only with definitive evidence that the attempt could incur no charge. A missing receipt or an empty remote search leaves the result unknown.
- When recording a report fails, `SettlementFailure` carries the exact sanitized attempt and report, including its original report ID, and `settlementCode()` names the ledger failure. Persist those details in the caller's durable work and retry through `ProviderBudget.reconcile`. Retry only `STORE_UNAVAILABLE`; other codes are permanent conflicts. A ledger retry uses the existing reservation and replays the report idempotently. An `Error` from the adapter callback is recorded as an unknown outcome before it propagates.
- Reconciliation replaces the hold with measured terminal usage or releases a proven unsent attempt. Incomplete evidence, an adapter exception or an interrupted transaction retains the full hold. A retry needs a new ordinal for the same invocation and a confirmed failed or unsent predecessor. Retry limits and any business-effect reconciliation remain the caller's responsibility.
- If verified usage exceeds the per-attempt bound, the ledger preserves the larger measured amount and sets a database-wide accounting hold. The hold stops later admissions across UTC days. Settlement of existing attempts remains available, including after access to their repository is revoked.
- An authenticated report can contradict accepted usage or outcome. V24 retains each such report with `reconciliation_conflict`, including observations below the bound. The ledger compares the highest observed input and output values across accepted usage and conflicting reports for the same attempt. If a report establishes an overage, the accounting hold commits with the evidence before the caller receives a conflict. Accepted usage, charges and outcome stay intact for rejected reports. Replaying the same report returns the same conflict and keeps one record per ID.

## Configure and inspect quotas

The database administrator sets limits through the single `provider_budget_policy` row. Each installation, repository and PR gets its scope's configured ceiling, and all work shares the global ceiling. Repository and PR totals follow their stable GitHub IDs across installation changes. All four scopes must have space in both dimensions. Every admitted attempt stays in its database-clock UTC admission day, including when settlement arrives later. A quota reduction applies to subsequent admissions. Run all metered writers for a shared quota against the same primary PostgreSQL database.

For example, in an isolated test database, set a daily global cap of 100,000 tokens and USD 1.00, with lower caps at each scope.

```sql
UPDATE provider_budget_policy
SET global_tokens = 100000, global_usd_micros = 1000000,
    installation_tokens = 50000, installation_usd_micros = 500000,
    repository_tokens = 25000, repository_usd_micros = 250000,
    pr_tokens = 10000, pr_usd_micros = 100000
WHERE singleton;
```

Grant the runtime service role SELECT on `provider_budget_policy` and UPDATE on its `singleton` column for policy row locking. The column can only retain its fixed value. Grant SELECT and INSERT on both ledger tables, INSERT on `provider_budget_denials`, and limit UPDATE to the reconciliation columns of `provider_usage_attempts`. Use a separate migration owner and reserve updates to quota columns and `cleared_through_report` for database administrators. Keep ledger access restricted. Account labels are deployment metadata and must exclude credentials.

After an overage, investigate the affected provider bounds and reconcile in-flight attempts. Review reports marked `reconciliation_conflict` alongside the attempt's accepted charges to see the contradictory evidence. To clear reviewed incidents, take the policy row lock in an administrator transaction and advance `cleared_through_report` to their latest reviewed `report_sequence`. Overage reports above that sequence continue to block new admissions. Reports and measured charges remain in the ledger.

The attempts table records current accounted balances. The report table keeps the sequence of observations with their redacted reasons. This query groups measured cost and consumed quota at each attribution, while counting attempts with unresolved billing.

```sql
SELECT budget_day, provider, model, billing_account, installation_id, repository_id, pr_number,
       sum(usd_micros) AS measured_usd_micros,
       sum(charged_usd_micros) AS accounted_usd_micros,
       sum(input_tokens) AS measured_input_tokens,
       sum(output_tokens) AS measured_output_tokens,
       sum(charged_tokens) AS accounted_tokens,
       count(*) FILTER (WHERE outcome IS NULL OR outcome = 'UNKNOWN') AS unresolved_attempts
FROM provider_usage_attempts
GROUP BY budget_day, provider, model, billing_account, installation_id, repository_id, pr_number;
```

## Rollout and verification

V22 is additive. V17 Codex sandbox lifetime holds use sandbox-specific units. Live Codex metering requires a verified account, exact-attempt usage and an enforceable upper bound per call. Per-attempt attribution remains unverified under [Issue #42](https://github.com/stevdrey/pr-review-orchestrator/issues/42). Each provider adapter must verify the billing mechanism before activation, including when the account has a ChatGPT subscription. Verification here uses a fixture adapter with synthetic usage. Provider-side billing outside the verified bounds is recorded and stops new admissions when detected.

The PostgreSQL fixture exercises duplicate sends across workers and transaction rollback, independent token and USD caps, repository reinstallation, partial failure settlement, ambiguous crashes and provider overage. It also covers conflicting reports before and after settlement, overages revealed by combining observations, and idempotent replay before and after an operator clears the hold. In the concurrency fixture, ten workers compete for a global cap of 70 USD millionths. Two attempts at 35 USD millionths commit and consume the entire monetary budget. For binary rollback, stop metered writers and retain V22–V24 and the accounting history.

On 2026-11-28, `./gradlew --offline clean build` passed **464 tests** on JDK 27 and disposable PostgreSQL, including all 21 provider budget cases. The Gradle reports recorded zero failures, errors or skips.
