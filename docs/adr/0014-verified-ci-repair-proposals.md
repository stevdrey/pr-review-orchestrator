# ADR 0014 — Verify CI repair proposals in disposable offline sandboxes

**Status** Accepted for the opt-in operator path in [issue #36](https://github.com/stevdrey/pr-review-orchestrator/issues/36).

## Context

A failed GitHub run is evidence about a specific repository and commit. Workflow scripts, logs, source archives and proposed changes may contain untrusted content. A worker's successful exit establishes that it submitted bytes. A separate test result is needed before those bytes become a tested proposal.

## Decision

Use an authorized, journaled failure of a configured required workflow at the current PR head. An operator approves the observation, source archive, diagnosis, test profile, two immutable image IDs and literal edit paths. Send only the structured task and source to the offline proposer. Use [ADR 0012](0012-ephemeral-fix-worker.md) containment and [ADR 0013](0013-fix-worker-database-roles.md) function-only database roles.

First run a reviewed reproduction recipe on the original source. The same verifier image runs the same recipe on the proposed patch applied to a fresh archive in a separate container. Accept an allowlisted regular-text diff only after the named failure reproduces on the baseline and the recipe passes on the patched copy. Store the test and patch provenance with the existing attempt. Recheck current CI evidence and authority before release. A newer observation at the same head visit can preserve the approval while the approved workflow remains failed. A pass of the approved workflow ends that approval even if the workflow later fails again.

One attempt consumes the existing PR/head slot. Compare the normalized failure fingerprint with the latest earlier repair for the same workflow on a different SHA that produced a candidate. Skip the comparison if the workflow or all required CI passed in between, or a human resumed the PR. An identical failure pauses the PR through its existing no-progress transition. Persist the pause and consume its SHA key in the same transaction. An authorized human can resume the PR.

## Consequences

The repair command adds no GitHub permissions and uses no model entitlement or paid provider. Each admission can start up to three serial, separately bounded containers. The approved recipe and verifier image are trusted for interpreting the result. A PR's own scripts can manipulate their return values, so approval requires a recipe that identifies the expected failure and is protected from the candidate patch. Release creates a private proposal for human review. Application to a branch and merge continue through their separate authorized workflows.

## Alternatives

A webhook-triggered job would need a separately authorized credential and automation contract. Running the proposer and its tests in the same container would let the proposer influence the verification result. Passing raw CI logs to the worker would expose more content than the bounded task requires.

## Verification and rollback

Test restricted logins, same-head and superseded observations, patch scope, baseline reproduction, candidate verification, no-progress replay and concurrent pause attempts. Qualify the image and Podman runtime on the target worker host. Disable the repair flag and withdraw the function grants to roll back behavior while retaining the journal and outputs. See the [operator guide](../development/ci-repair.md).
