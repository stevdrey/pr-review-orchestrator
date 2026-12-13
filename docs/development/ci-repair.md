# Tested CI repair proposals

[Issue #36](https://github.com/stevdrey/pr-review-orchestrator/issues/36) adds the opt-in `propose-ci-fix` operator command. It uses an authorized, current workflow failure and the [isolated offline worker](fix-worker.md) to produce a tested patch for human review. See [ADR 0014](../adr/0014-verified-ci-repair-proposals.md).

## Approve a repair

1. Use an authorized GitHub read to confirm the open PR's exact head and the latest attempts for the configured required workflows. Reconcile the result through the [CI evidence path](ci-and-iteration-policy.md). The sandbox reconciler can do this for its configured PR. An operator with audit access can read the persisted observation below. Older observations need a fresh reconciliation after V36.
2. Select a preapproved test profile for the specific failure. The profile names a stable diagnosis and a fixed verification recipe, such as the failure of a particular regression assertion. The operator supplies a diagnosis code from `TEST_FAILURE` or `BUILD_FAILURE`. Only the configured workflow ID, head SHA, diagnosis code, test profile and editable file names enter the task. The command accepts no CI log, stack trace or free-text instruction.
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

## Results and recovery

- `PROPOSED` means the baseline reproduced and the candidate passed under the same approved recipe. The command writes a mode 0600 patch to a new path. PostgreSQL stores the original archive digest, patch digest, image IDs, workflow and observation, diagnostic fingerprint and approved path-list digest. Record the trusted configuration with the run to reproduce it.
- `NOT_REPRODUCED`, `NO_PATCH`, `OUT_OF_SCOPE` and `TEST_FAILED` distinguish a passing baseline, empty proposal, unsupported edit and a patched copy that still reproduces the expected failure. A different test failure or harness error returns `WORKER_FAILED`. Timeouts, cleanup holds and stale evidence also withhold the patch.
- A replay or already consumed SHA starts no container. Equal failure fingerprints at distinct SHAs produce `CI_NO_PROGRESS`. The comparison uses the latest earlier attempt that ended as `PROPOSED`, `STALE`, `TEST_FAILED` or `OUT_OF_SCOPE`. Other results are skipped because they produced no candidate. A pass of the workflow or of all required CI, or a human resume, resets the comparison. The PR is durably paused and its transition points to the repair audit row. An authorized resume clears the hold and retains the spent SHA.
- Admission requires the exact latest observation. At release, a newer observation for the same head visit is accepted if it still shows the workflow failed. Any other result or a head update or confirmation returns `STALE`.
- The existing one-job database limit and recovery role apply. The timeout is per container. Each approved job can start up to three containers consecutively. Follow [worker recovery](fix-worker.md#budgets-kill-switch-and-recovery) if cleanup cannot be established.

Disable `ci-repair.enabled` or remove the worker permit to stop launches. Retain V36 and the audit rows during rollback. Production images, live GitHub operation with this command, Codex, Claude Code and hosted provider integrations require separate qualification. The supported execution path is local and offline.

## Local verification

The offline Gradle clean build on Java 27 ran 876 tests with PostgreSQL 17 in Testcontainers. It passed 873 and skipped the three opt-in Podman host tests. A temporary Gradle init script set `maxParallelForks = 3` for this run. The PostgreSQL fixture exercised a restricted operator login, stale and superseded observations, a passing-CI reset, concurrent no-progress admission and replay after human resume.

`python3 -B -m unittest discover -s ops/ci-repair` passed all three tests, including reproduction on a synthetic tar and a passing result after applying a real Git diff. The packaged command returned `DISABLED` with default configuration. Rootless Podman could not initialize its user namespace on this host, so the three-container execution still requires host qualification.
