# ADR 0010 — Coordinate review publication with managed branch updates

**Status** Accepted for the isolated pilot. Local implementation is available behind explicit activation. The isolated GitHub pilot verified the exclusive writer and native review publication. Production deployment remains separate.

**Date** 2026-11-30

## Context

[Issue #33](https://github.com/stevdrey/pr-review-orchestrator/issues/33) requires native review comments on verified changed lines and no publication against a stale PR head. GitHub permits a review on a historical commit and its review write has no atomic expected-head condition. A final preflight read therefore leaves a race with ordinary pushes.

## Decision

Start with one pre-provisioned, exact same-repository PR source branch under `review/*`. An active GitHub rule restricts creation, updates and deletions on the managed ref. A dedicated writer App is the sole bypass actor. Rule administrators are trusted to coordinate changes with a deployment shutdown and recovery. A trusted deployment authority must verify effective protection and approve each exact advance. Keep the review publisher's App separate. The writer's credential is available exclusively to the coordinated internal writer. Route updates through the service as fast-forwards from an approved expected SHA to an approved next SHA.

Key exclusion by GitHub's repository ID and exact branch name so independent clients targeting the same ref share it. PostgreSQL commits the permit before the network operation and commits its in-flight transition before the write. The publisher holds exclusion through GitHub preflight, publication, the post-send revision check and receipt settlement. The writer waits through an explicit retry and cannot bypass an unsettled permit. The runtime checks the PR's authoritative source repository and branch at the publication boundary. The last settled advance also constrains the local head check.

## Consequences

This preserves inline review comments and actionable general feedback on the managed PR. Review placement remains provider-neutral. The writers gain a single-repository `Contents: write` token scoped in application code to an exact protected ref. Publication uses `Pull requests: write` and its existing repository policy, approval and V28 replay controls. The gate retains metadata, not source code or credentials. It introduces no model calls or merge action.

An ambiguous result retains exclusion across process failure. Positive evidence resolves an applied advance and can support an audited publication recovery. A timeout alone gives no release authority. The GitHub ruleset and administrator trust are part of the safety boundary. Base-branch movement is checked separately. Atomic stability of both refs would require coordinating both writers.

## Alternatives

A final GET before posting, a pending review and compensating deletion cannot enforce the expected head for a native review. Commit-scoped Checks can serve unmanaged and fork heads if the issue scope changes to accept annotations and summaries in Checks. Broadly changing the protection of normal development branches would interrupt existing contributor workflows.

## Verification

Use independent PostgreSQL connections for writer and publisher, and a loopback GitHub server to test either operation winning, ambiguous receipts in both directions, ref/installation mismatch, explicit recovery and replay. Then run the isolated GitHub pilot to verify real ruleset behavior, denied direct updates, App permissions and native review rendering. See the [provisioning and recovery guide](../development/managed-review-branch.md).
