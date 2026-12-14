# Tested CI repair proposals

[Issue #36](https://github.com/stevdrey/pr-review-orchestrator/issues/36) adds the opt-in `propose-ci-fix` operator command. It uses an authorized, current workflow failure and the [isolated offline worker](fix-worker.md) to produce a tested patch for human review. See [ADR 0014](../adr/0014-verified-ci-repair-proposals.md).

## Approve a repair

1. Use an authorized GitHub read to confirm the open PR's exact head and the latest attempts for the configured required workflows. Reconcile the result through the [CI evidence path](ci-and-iteration-policy.md). The sandbox reconciler can do this for its configured PR. An operator with audit access can read the persisted observation below. Older observations need a fresh reconciliation after V36.
2. Select a preapproved test profile specific enough to reproduce the intended failure, such as a particular regression assertion. The operator supplies a diagnosis code from `TEST_FAILURE` or `BUILD_FAILURE`. The fingerprint identifies the operator-approved failure category. It hashes the workflow ID, diagnosis code and profile name. Distinct failures assigned the same values will compare equal. Only those values, the head SHA and editable file names enter the task.
3. Export the exact approved head to an uncompressed tar and record its digest as in the [worker guide](fix-worker.md#run-a-proposal). Preload the separately reviewed proposer and verifier images. Pin both image IDs, the workflow and the exact editable files in trusted configuration. Use an allowlist of up to 16 paths. Keep the reproduction recipe and test fixtures outside the editable scope.
4. Run the command with the exact head, archive digest and CI observation UUID. Review the result using the current live PR head before applying the proposal through a separate authorized process.

The application accepts only a complete authoritative CI read with an unambiguous failed attempt for the selected required workflow. `check_run`-only evidence is outside the repair command's supported inputs. Inspect the exact UUID for the latest local observation or head transition using the database audit role.

```sql
SELECT transition_id, resulting_head_sha, action, ci_status, failed_workflow_ids
FROM pr_review_transitions
WHERE installation_id = 101 AND repository_id = 1001 AND pr_number = 7
    AND action IN ('RECONCILE_CI', 'UPDATE_HEAD', 'CONFIRM_HEAD')
ORDER BY resulting_version DESC LIMIT 1;
```

Apply V36 using the regular migrator. Grant the dedicated fix worker operator role execution rights on the existing operator authorization function and the two repair functions. Admin and recovery remain separate.

V36 changed during review before merging. Use a fresh disposable database if a local pilot applied an earlier V36 checksum. An upgrade from V35 uses the regular migration path.

```sql
GRANT EXECUTE ON FUNCTION public.fix_worker_operator_allowed(bigint, bigint, bigint),
    public.reserve_ci_repair(uuid, bigint, bigint, integer, text, bigint,
        text, text, uuid, bigint, text, text, text),
    public.finish_ci_repair(uuid, bigint, bigint, integer, text, bigint, text, text)
TO pro_fix_alice;
```

In addition to the [base worker configuration](fix-worker.md#run-a-proposal), configure the following values. These are examples.

```yaml
orchestrator:
  fix-worker:
    ci-repair:
      enabled: true
      workflow-id: 55
      test-profile: parser-empty-input
      verifier-image-id: "sha256:<approved-verifier-image-id>"
      files: "src/main/java/example/Parser.java,src/main/java/example/Token.java"
```

```sh
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar \
  propose-ci-fix "$approved_head" "$archive_sha256" "$source_tar" "$new_patch_path" \
  "$ci_observation_uuid" TEST_FAILURE
```

## Image contracts

The fixed entry point in each image is `/usr/local/bin/fix-worker`. It receives one stage argument and a binary stream. The first four bytes are the unsigned big-endian archive length, followed by that many archive bytes. The bytes after the archive form the stage payload. The same sandbox flags and kill switch apply to each stage.

| Stage | Image | Payload | Expected result |
| --- | --- | --- | --- |
| `BASELINE` | Verifier | Empty | The approved failure reproduces |
| `PROPOSE` | Proposer | ASCII lines for head SHA, workflow ID, diagnosis code, profile and one line per sorted path | One candidate Git unified diff, or empty stdout |
| `PATCHED` | Verifier | The accepted candidate diff | The same recipe passes on a separately extracted copy |

Install [the verifier](../../ops/ci-repair/verify_ci_fix.py) in the verifier image as its entry point, with Python 3.12 or newer and Git preinstalled. Supply an immutable `/usr/local/bin/reproduce-ci` script. It runs from the extracted source directory with no arguments. It must run the intended check and exit 0 for a pass, 1 for the specific expected failure and another code for harness errors or a different failure. The verifier discards script diagnostics and emits only a fixed result marker. Review the recipe for false positives on both the original and patched copy. Use an image-bundled or otherwise independently trusted assertion when repository code can influence the test result.

The verifier accepts regular files and directories in a bounded uncompressed tar. The patch format supports UTF-8 Git diffs for existing nonexecutable files with normal newline-terminated hunks. Binary diffs, file additions, removals, renames, permission changes and paths outside the approved list are rejected. For an eligible working-tree edit, `git diff --no-ext-diff --no-textconv -- path/to/file` emits the expected format for the proposer.

The verifier starts the recipe with only `PATH=/usr/local/bin:/usr/bin:/bin`, `HOME=/workspace` and `TMPDIR=/tmp`. Rebuild the verifier image, qualify the recipe with this environment and pin the new image ID before rollout. Keep credentials out of the image, source and workspace. Environment filtering cannot protect secrets embedded in those inputs.

## Results and recovery

- `PROPOSED` means the baseline reproduced and the candidate passed under the same approved recipe. The command writes a mode 0600 patch to a new path. PostgreSQL stores the original archive digest, patch digest, image IDs, workflow and observation, diagnostic fingerprint and approved path-list digest. Record the trusted configuration with the run to reproduce it.
- `NOT_REPRODUCED`, `NO_PATCH`, `OUT_OF_SCOPE` and `TEST_FAILED` distinguish a passing baseline, empty proposal, unsupported edit and a patched copy that still reproduces the expected failure. A different test failure or harness error returns `WORKER_FAILED`. Timeouts, cleanup holds and stale evidence also withhold the patch.
- Each approved job consumes its SHA, including a job that returns `NO_PATCH`. An empty proposal stops before patched verification and does not enter failure history. A fresh SHA can receive a new operator-approved job after an empty proposal.
- Equal failure fingerprints at distinct SHAs produce `CI_NO_PROGRESS`. Compare the latest earlier attempt **for that workflow** that ended as `PROPOSED`, `STALE`, `TEST_FAILED` or `OUT_OF_SCOPE`. A pass of that workflow or of all required CI, or a human resume, resets the comparison. The PR is durably paused and its transition points to the repair audit row. An authorized resume clears the hold and retains the spent SHA.
- Admission requires the exact latest observation. At release, a newer observation can preserve approval if the workflow continues to fail during the same head visit. Any intervening pass of the approved workflow or of all required CI ends that approval, even if the approved workflow subsequently fails again. A pass of another workflow alone leaves it eligible. A head update or confirmation also returns `STALE`.
- The single database slot covers all three stages. Each container has its own execution timeout, for a combined allowance of 180 seconds by default or 360 seconds at maximum configuration. Probe, create, cleanup and database time are additional. An early stop skips subsequent stages. Follow [worker recovery](fix-worker.md#budgets-kill-switch-and-recovery) if cleanup cannot be established.

Disable `ci-repair.enabled` or remove the worker permit to stop launches. Retain V36 and the audit rows during rollback. Production images, live GitHub operation with this command, Codex, Claude Code and hosted provider integrations require separate qualification. The supported execution path is local and offline.

## Human handoff

The local command returns the outcome to the initiating operator. For [issue #37](https://github.com/stevdrey/pr-review-orchestrator/issues/37), an audit administrator can run [ci-repair-handoff.sql](ci-repair-handoff.sql) to trace each admitted repair to its operator, PR, head, observation and result. Keep the operator on function-only grants. The query reads existing records and includes historical outcomes. Match the attempt ID and check current PR state before acting.

| Human action | Next step |
| --- | --- |
| `CHECK_WORKER` | Confirm the worker is running. Investigate lost launchers under the recovery procedure. |
| `VERIFY_CLEANUP` | Keep the global slot held until an administrator verifies removal and [recovers the attempt](fix-worker.md#budgets-kill-switch-and-recovery). |
| `REVIEW_PAUSE` | Follow `pause_id` to the no-progress transition. Compare the failed repairs and require a human decision before resuming. |
| `INVESTIGATE` | Inspect the reason, current CI, authority and approved scope. No patch is available for release. A recovered slot still leaves its SHA spent. |
| `REVIEW_PATCH` | Verify the artifact digest, current head, scope and test evidence independently. The result is recorded before the file is written, so the artifact may be absent if the permit was removed or the write failed. In that case there is nothing to apply and the SHA stays spent. A new head needs a new approval. Applying, pushing and merging require separate authorization. |

Pre-admission denials create no worker attempt. This handoff uses the local command and the audit history. It sends no GitHub message and records no human acknowledgment. See the [abuse-case evidence](../architecture/testing-strategy.md#auto-fix-abuse-cases-and-loop-termination).

## Rootless runtime qualification

Run on a [qualified worker host](fix-worker.md#provisioning) with a [verified Java 27 JDK](../security/java-runtime.md), rootless Podman and a disposable Docker PostgreSQL service for Testcontainers. Preload an approved local fixture base with `/usr/bin/python3` (3.12+), `/usr/bin/git`, a POSIX shell and standard utilities. Set `FIXTURE_BASE` to its local image ID or reference. Stage only the synthetic files and the shipped verifier as image build context.

```sh
fixture_context=$(mktemp -d)
cp src/test/resources/ci-repair/Containerfile src/test/resources/ci-repair/propose.py \
  src/test/resources/ci-repair/reproduce-ci src/test/resources/ci-repair/verify-environment \
  ops/ci-repair/verify_ci_fix.py "$fixture_context/"
proposer=$(podman build --network=none --pull=never --build-arg "FIXTURE_BASE=$FIXTURE_BASE" \
  --target proposer -q "$fixture_context")
verifier=$(podman build --network=none --pull=never --build-arg "FIXTURE_BASE=$FIXTURE_BASE" \
  --target verifier -q "$fixture_context")
./gradlew --offline bootJar
FIX_WORKER_CI_HOST_CANARY=synthetic FIX_WORKER_CI_PROPOSER="sha256:${proposer#sha256:}" \
  FIX_WORKER_CI_VERIFIER="sha256:${verifier#sha256:}" \
  FIX_WORKER_CI_JAR=build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar \
  ./gradlew --offline test --rerun-tasks --info \
  --tests '*DatabaseIntegrationTest.packagedCiRepairRunsTwoImagesAndSettlesItsSlot'
```

Record the commit SHA, kernel, Podman version, image IDs and per-case times. The opt-in fixture runs the packaged command against a scoped database login. It checks a successful repair, a passing baseline, an empty proposal, an out-of-scope edit and an ineffective patch. It checks the private output, attempt digests and container removal. Confirm the positive case used three distinct containers and retained its database reservation throughout. Also exercise the [worker host negative controls](fix-worker.md#verification-and-provider-boundaries) and confirm that stale CI evidence and uncertain cleanup prevent release.

## Verification history

- On [`a710697`](https://github.com/stevdrey/pr-review-orchestrator/commit/a710697c3fa8bee7ddfe6612d9553f3e4e30c852), `./gradlew --offline --init-script <three-fork-init.gradle> clean build` passed 873 of 876 Java tests and skipped the three opt-in Podman host tests. `./gradlew --offline test --tests '*ProposeCiFixTest' --tests '*DatabaseIntegrationTest' --tests '*CiEvidenceTest'` passed all 44 focused tests. `python3 -B -m unittest discover -s ops/ci-repair` passed its three verifier tests.
- For [`6634811`](https://github.com/stevdrey/pr-review-orchestrator/commit/6634811a5ab2057fa9bcc7a073518cc503741389), the author reported 878 of 881 tests passing with three opt-in skips from `./gradlew --offline clean build`, plus three passing Python verifier tests. The [Java CI run](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/49048061674/job/150870178449) passed Gradle and the Python checks on its merge candidate.
- The [issue #36 host run](https://github.com/stevdrey/pr-review-orchestrator/pull/91#discussion_r4901644077) used rootless Podman 6.2.1 on Fedora 45. Rebuild both fixtures for each qualification. The [issue #37 review](https://github.com/stevdrey/pr-review-orchestrator/pull/92#discussion_r4909112641) tracks the new credential and diagnostic controls.
