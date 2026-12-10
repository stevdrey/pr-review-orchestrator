# ADR 0013 — Separate fix worker database roles

**Status** Accepted for the opt-in operator path in [issue #35](https://github.com/stevdrey/pr-review-orchestrator/issues/35). This specifies the database boundary of [ADR 0012](0012-ephemeral-fix-worker.md).

**Date** 2026-12-08

## Context

The fix worker needs to persist a reservation and settle it after container cleanup. A recovery administrator must be able to release a held slot after confirming that the container is gone. Operator table permissions can bypass those checks and alter audit records.

## Decision

Follow the named-login pattern of [ADR 0009](0009-versioned-repository-review-policy.md). Give each operator a dedicated database login with execution rights on scoped authorization, reservation and settlement functions. Check the authenticated session login, actor and repository scope in PostgreSQL. Bind new attempts to that login and permit it to settle only its own running attempts. Recheck live authority and head when accepting a proposal. Keep the global slot held after uncertain cleanup.

Give a separate recovery login execution rights on the recovery function. Reserve grant provisioning and audit inspection for the database owner or authorized database administrators. Use row-level security on the worker tables so legacy direct grants cannot access their rows. The table owner also owns the functions.

## Consequences

No additional GitHub or provider permissions are needed. V34 preserves V33 audit rows and consumed approval keys without assigning an inferred login to a legacy attempt. An outstanding legacy attempt requires administrative recovery. Operators that used V33 table privileges must switch to dedicated function-only logins before activation.

## Alternatives

The V33 prototype used direct table grants for row locking. Scoped functions keep row locks and attempt transitions under the database owner and expose narrower operations to the operator and recovery roles.

## Verification

Connect as real restricted PostgreSQL logins to test same-scope settlement, wrong-owner denial, denied direct table access, denied operator recovery and authorized administrator recovery. Exercise the V33 upgrade with an existing attempt and legacy privileges. See the [operator guide](../development/fix-worker.md).
