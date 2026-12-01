# Managed review branch pilot

The [issue #33](https://github.com/stevdrey/pr-review-orchestrator/issues/33) publisher takes a durable permit on a pre-provisioned GitHub source ref. The approved branch writer uses the same permit. This lets the publication retain native GitHub review comments while excluding changes to the head from the final verification through the remote write and receipt. See [ADR 0010](../adr/0010-managed-review-branch.md).

## Provision and activate

1. Use an isolated repository, a disposable PostgreSQL database, and a same-repository PR with one exact source branch such as `review/issue-33`. Its normal work branch stays writable. Provision the managed source branch and open the pilot PR ahead of time.
2. Configure an active branch ruleset that restricts creation, updates and deletion on that exact ref. Make the dedicated writer App the only bypass actor. Manage rule changes and writer-key access as privileged operations. Stop the pilot and reconcile every outstanding permit before changing that policy. Verify direct writes using an actor with repository write access and without ruleset bypass. [GitHub rulesets](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets)
3. Register separate App installations for the pilot repository. The publisher needs `Pull requests: write`. The dedicated writer needs `Contents: write` for the fast-forward and uses a read-scoped token during recovery. Keep its key exclusive to this process. A trusted `ManagedBranchAuthority` bean verifies the exact branch's effective restrictions and sole bypass App and approves the authenticated actor and exact expected/new commit pair. Obtain protection evidence from a trusted source that can read bypass actors. A ruleset response with a hidden or missing bypass list is insufficient. The App obtains bounded repository-scoped tokens. [Get a repository ruleset](https://docs.github.com/en/rest/repos/rules#get-a-repository-ruleset) · [Update a reference](https://docs.github.com/en/rest/git/refs#update-a-reference)
4. Allowlist both exact installation/repository pairs and record active installation memberships. Configure the [publication authority and App login](finding-publication.md#activation-and-authorization), set `orchestrator.github.enabled=true`, and configure these settings under `orchestrator.finding-publication`: `enabled`, `repository-id`, `branch`, `publisher-installation-id`, `writer-app-id`, `writer-installation-id`, and `writer-private-key-file`. Mount the writer key as a secret. Deploy one shared database for all replicas with those credentials. If the migration and runtime roles are separate, grant the runtime role access to the V29 journal and usage of its completion-order sequence.
5. Invoke the internal `AdvanceManagedReviewBranch.advance` with an approved actor, command UUID, current SHA and next SHA already available in GitHub. Run `PublishReviewFindings.publish` with the original approved, structured result from the opted-in review provider. Authorization and provider/policy prerequisites still apply.

A competing command receives `OUTCOME_UNKNOWN` while the ref has an active permit and can retry explicitly. The writer rechecks authorization and the exact old SHA. It also confirms through GitHub's compare API that the new SHA is strictly ahead of the old one, and sends a fast-forward update only. A definitive 4xx response to the update (other than 408) returns `REMOTE_REJECTED` and releases the permit. It returns false on exact replay of a completed advance. The reviewer rejects foreign or unmanaged source refs. Both reject locally superseded heads even when GitHub returns an old read. The publisher reads the base SHA immediately before and after submitting. Changes to the base are outside the managed-head guarantee.

## Recovery and rollout

Inspect V29 while using trusted operator access:

```sql
SELECT repository_id, branch_name, kind, operation_id, fence,
       expected_head, next_head, state, created_at
FROM managed_review_branch_operations
WHERE state IN ('PREPARING', 'IN_FLIGHT');
```

A `PREPARING` permit has yet to cross the write guard. Stop the owning worker before recovering the exact row. For `ADVANCE`, remove only the exact `PREPARING` permit, matched by kind, repository, branch, operation ID and fence. For `PUBLISH`, run the [atomic recovery statement](recover-preparing-publication.sql) with those observed identifiers. It clears the branch permit and any matching V28 `ATTEMPTED` row created during that permit in one statement. Confirm that `branch_permits_cleared` is 1. A result of 0 requires investigation and leaves the journals intact. A concurrent transition to `IN_FLIGHT` prevents the deletion. Retain settled receipts and incident evidence.

An ambiguous `ADVANCE` remains `IN_FLIGHT`. Invoke the approved `AdvanceManagedReviewBranch.confirm` with the original command to test positive evidence. The protected ref must point to the exact new SHA. Recovery records the advance without resending the PATCH. An observation of the old SHA leaves the permit held.

An ambiguous `PUBLISH` remains held, and so does a `HEAD_UNCONFIRMED` receipt. A `BASE_UNCONFIRMED` receipt releases the permit because the post-send read confirmed the managed head. If releasing a permit fails after a settled publication, the caller receives `HUMAN_INTERVENTION_REQUIRED` rather than a replayed receipt. A trusted operator must obtain a positive receipt for the exact PR, approved App author, reviewed SHA and hidden `review-request` UUID in the review body, then verify that the managed head and its exclusive-writer policy still agree. Preserve `HEAD_UNCONFIRMED` in V28 unless the original base SHA is also verified. Use the exact branch, operation ID and fence to reconcile that permit transactionally with the V28 publication receipt. If V28 already has the same settled receipt, retain it. Otherwise record the confirmed review ID on the existing matching V28 attempt in the same transaction that removes the exact V29 `IN_FLIGHT` permit. An empty remote search, lack of a response or an expired token gives no proof that a write did not occur. Keep the permit when evidence is missing or conflicts. Never recycle a request UUID to bypass reconciliation.

For rollback, disable both entry points, preserve both journals and reconcile outstanding effects before giving any actor permission to advance the managed head outside the gate.

## Verify the isolated GitHub pilot

- Under a collaborator identity that ordinarily has repository write access, try advancing the exact managed ref and confirm the ruleset rejects it. Verify that an approved fast-forward through the dedicated App succeeds.
- Pause the publisher with a test barrier after the durable `IN_FLIGHT` transition. Attempt the exact writer command concurrently, confirm the head stays unchanged, release the publisher and explicitly retry the writer. Repeat with the writer winning first and verify the old findings produce zero review writes.
- Verify the native review's author, commit ID, inline locations and general body. Drop a review or writer response in a controlled test environment and confirm recovery requires positive evidence. Record the ruleset ID/version and sanitized test receipts.

## Local evidence

On 2026-11-30, `./gradlew --offline clean build` passed all **570 tests** with disposable PostgreSQL and loopback GitHub. The managed branch fixture exercised **7 scenarios**. The production store composition test observed its committed in-flight permit on a separate connection before sending and verified its retention after an ambiguous receipt. These local cases also exercised ambiguous receipts and recovery. The live pilot below verifies the GitHub ruleset and App permissions.

## Live GitHub evidence

On 2026-11-30, PR #1 in the public synthetic sandbox exercised ruleset `28376619` on `refs/heads/review/issue-33`. GitHub reported active creation, update and deletion restrictions with writer App `5988631` as the sole bypass. A direct fast-forward push by the authenticated repository owner was rejected with `GH013` and the head stayed at `dffacafc7f9adf065bde294ae468d733859cbb49`.

A live probe used the production writer, scoped GitHub token adapter and V29 gate with disposable PostgreSQL. The author's approved advance was denied while a **synthetic publication barrier** held the committed permit on an independent connection. After release, the writer App advanced the live PR head to `93d2dc718a6661aa7ecfc44e094f49dbc40d829a`. The probe verified its durable `ADVANCED` receipt, a no-op replay and rejection of a publication attempt for the old SHA before its effect. An independent GitHub PR read confirmed the final head. This probe did not submit a native review.


A second probe exercised the production publication service, the V28 receipt store, the V29 gate and the live GitHub review adapter. The baseline and completed provider result were synthetic fixtures in disposable PostgreSQL. The probe made no live provider calls. The writer's valid next fast-forward was denied while the native review held its committed permit. GitHub confirmed review `6108958630` with general feedback and inline comment `4736618310` on line 1 of `fixture/review.txt` on `93d2dc718a6661aa7ecfc44e094f49dbc40d829a`. The same request returned `DUPLICATE` with review ID `6108958630` before the verification step. A read-only audit confirmed one review, its two stable finding IDs, the current PR head and the unchanged sole-writer ruleset. The [sanitized GitHub API capture](evidence/issue-33-managed-branch-pilot.json) preserves those fields for review after sandbox teardown.

The initial verification command stopped after publication and replay because GitHub's per-review comments response omitted the line and side fields. A separate read-only audit joined the same comment ID to the PR comments response, which supplied line `1`, side `RIGHT` and the exact commit. No second review was sent. Lost responses and recovery were simulated locally. The pilot establishes behavior for this protected source ref and does not establish deployment behavior for other repositories or atomic stability of the base branch.
