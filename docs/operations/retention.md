# Retention and deletion policy

**Proposed deployment defaults, unverified in staging and production.** The service has no general purge job, immutable audit store or per-repository erasure tool. These are operator procedures. Before admitting a repository, the data owner must approve the schedule, storage locations, provider terms and any shorter limits. Leave the path disabled if a required deletion deadline cannot be met safely.

## Collect less

Treat IDs, actor logins, paths, timestamps, SHA values, hashes, reasons and financial metadata as private. Restrict access by role and installation/repository scope. Encrypt storage, backups and transport. Audit access and export to a separate, protected log. Only trusted deployment-wide observers may inspect cross-repository data.

- Do not log or export authorization and signature headers, cookies, URL parameters, form or webhook bodies, raw exceptions from providers, SQL parameters, source, diffs, review prose, CI output, prompts or credentials. Disable wire tracing and heap dumps. Apply the same filters at the proxy, collector and monitoring system.
- Use stable error codes and opaque correlation IDs in private diagnostics. For an incident keep only the actor, time, necessary scope, release and head SHAs, operation IDs, decisions and outcomes. Keep human reasons brief and free of secrets. Share sanitized counts in public reports.
- Review each external processor's retention, deletion and geographic controls before authorizing egress. Local deletion cannot recall GitHub comments or provider copies. [OpenAI request settings](../development/openai-deep-review.md#accounting-and-failure-handling) alone cannot establish account-level retention.

## Schedule

| Data | Responsible role and default |
| --- | --- |
| Secrets and bearer credentials | The credential owner uses the [rotation and revocation procedure](credentials.md). Keep raw credentials only in the secret store and authorized consumers for the approved lifetime. Revoke on scope loss. Viewer, owner and MCP grants expire within 15 minutes. Expiry does not erase their database records. |
| Temporary worker files and restore workspaces | The operator removes private archives and drill databases after use. Keep an untrusted proposal until handoff or seven days from creation, whichever comes first. Exclude these files from routine host backups. Preserve the attempt and artifact digest. |
| Redacted operational logs and traces | Operations expires them after 14 days. Keep restricted incident records and access audit exports for 90 days after closure or event, respectively. Review exceptions with the security owner. |
| Database backups, WAL and replicas | The DBA maintains a rolling 30-day recovery window with daily backups. Expire copies after 30 days only once newer verified chains cover the approved window. Keep any required preceding base and dependent WAL together. Track regional copies, versions, decryption keys and actual expiry. Replicas follow primary deletions. |
| PR state, evidence, dispositions, audit, policy, grants and accounting | The data owner reviews necessity every 90 days and at offboarding. Keep records for the active service lifetime of the scope, plus a 90-day restricted review period after permanent retirement. Settle open incidents and holds and apply the dependency checks below before disposal. |
| Idempotency and authorization history | Retain for as long as the service can accept a replay, act on historical work, restore a backup or re-enroll the same scope. Preserve even after PR closure or installation removal. End retention only through verified retirement or a reviewed migration preserving equivalent protections. |

## Dependency checks and offboarding

1. Verify the requester's authority and identify affected stores, replicas, exports, processors and backup sets. Pause the scope, stop delivery and repairs, disable membership, remove the allowlist entry, revoke grants and subscriptions and reconcile pending effects. A closed PR or deleted GitHub comment is insufficient authority to purge evidence.
2. Check active investigations and retention holds. Record the owner, reason, scope, expiration and next review for each exception. Keep restricted copies isolated. Escalate conflicting deadlines to the data owner before expiry.
3. Have the DBA and service owner review dependencies together. **Never apply a blanket age-based DELETE** to the live schema.
   - [Ingress](../github/webhook-ingress.md#responses-and-replay) has no signed timestamp. Retain both delivery IDs and scoped body fingerprints. Requests can reference the original inbox row. Preserve command keys, send permits, notification receipts, subscriber deduplication, managed branch fences and consumed worker attempts.
   - Preserve the complete head history, inline and general evidence, dispositions, [owner journal](../adr/0016-owner-controls.md) and referenced grants. A missing decision can release a stop or change the effective finding. Keep unresolved effects, lifetime iteration slots, policy versions, usage holds and overage reports across UTC days and reinstallations.
4. Delete eligible external copies through their storage owners and verify absence. For shared database records require a reviewed migration and isolated restore, replay, access and accounting tests first. If deletion would reopen a permit or lose a hold, keep the scope isolated and escalate. For permanent deployment retirement, withdraw all traffic and future replay authority before destroying the database and remaining copies.
5. Track completed deletions and revocations outside the database until all older backups have expired. Reapply them before any restored service opens. Verify expiry in every store, including processor confirmations, then close the private record with dates, counts and any residual restrictions. Review overdue actions and failed expiry jobs monthly.
