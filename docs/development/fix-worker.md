# Isolated fix proposals

[Issue #35](https://github.com/stevdrey/pr-review-orchestrator/issues/35) adds an opt-in operator command. It runs one approved offline image against an archive of one current PR head and saves a bounded, untrusted proposal. The normal service starts without a fix worker. See [ADR 0012](../adr/0012-ephemeral-fix-worker.md).

## Provisioning

Use a dedicated Linux worker VM and a dedicated unprivileged OS account, with rootless Podman at `/usr/bin/podman`, delegated cgroup v2 controllers, a distribution seccomp profile and SELinux or AppArmor enabled. Keep the VM free of production checkout, container registry login, GitHub and model credentials. Trust and review the host's Podman/OCI configurations and installed runtime. Limit host network access to the scoped database connection and provision worker images separately. Qualify the exact host and runtime before admitting repository code.

Apply migration V33 using the regular migrator. Provision a scoped, named database login for the CLI. Bind it to the installation, repository and operator ID in `fix_worker_operators` with a trusted administrator. The login needs to read the relevant installation, repository, policy and PR state records and lock membership, PR and operator rows with `FOR SHARE`. PostgreSQL requires UPDATE privilege on at least one column of each relation whose rows the command locks. Keep this login dedicated. Grant SELECT and INSERT on `fix_worker_attempts` and column UPDATE on `status`, `patch_sha256` and `finished_at`. Reserve DELETE and recovery for administrators. The operator's OS and database login establish authority. The configured operator ID alone grants no access.

Preload one reviewed image. Pin the full local image ID in the form `sha256:<64 hex digits>`. Package a fixed executable at `/usr/local/bin/fix-worker`. It receives the raw source tar over stdin, extracts only inside the container and writes a proposal to stdout. Exit zero with empty stdout for no proposal. Use stderr for diagnostics, which the runner discards. Prebundle dependencies. Treat the image configuration, entry point and any commands the image runs as part of image review. Never embed credentials.

## Run a proposal

Confirm the live PR and full head SHA through an authorized read, reconcile the local PR state, and export that exact commit in a trusted checkout using `git archive --format=tar "$approved_head" > "$source_tar"`. Compute the file's SHA-256. Verify that only the approved repository's source is present. The runner verifies the archive digest and current local PR state. The operator supplies the link between those archive bytes and GitHub's commit. Transfer the archive and digest to a private staging directory on the VM.

Use an operator-controlled absolute permit path. Create the permit as a regular file when ready to allow jobs. The enclosing directory and private patch directory must be writable only by trusted operators. The example uses illustrative IDs. Set `DB_URL`, `DB_USER` and `DB_PASSWORD` for the dedicated login.

```json
{
  "orchestrator": {
    "github": { "repositories": { "101": [1001] } },
    "fix-worker": {
      "enabled": true,
      "permit-file": "/var/lib/pr-fix/enabled",
      "installation-id": 101,
      "repository-id": 1001,
      "pr-number": 7,
      "operator-id": 42,
      "image-id": "sha256:<approved-local-image-id>",
      "timeout-seconds": 60
    }
  }
}
```

Provide that configuration via `SPRING_APPLICATION_JSON` or a trusted Spring config file. Run the packaged command.

```sh
java -jar build/libs/pr-review-orchestrator-0.1.0-SNAPSHOT.jar \
  propose-fix "$approved_head" "$archive_sha256" "$source_tar" "$new_patch_path"
```

An active installation, allowlisted repository, matching database operator, matching local head, and absence of repository or PR holds are required. The result file is created with mode 0600 and must be a new path. Read the patch as untrusted data and verify the live PR head again before using the proposal. The audit hashes attest accepted bytes. The operator may need to investigate local artifact I/O even when the database records `PROPOSED`.

## Budgets, kill switch and recovery

- One active job per database and one attempt per installation/repository/PR/head SHA, including failed attempts. A busy database denies new reservations. The command never retries automatically.
- One CPU, 512 MiB memory with zero additional swap, 64 PIDs, 64 MiB workspace tmpfs, 16 MiB temporary tmpfs, 16 MiB input and 512 KiB output. The default runtime limit is 60 seconds and deployment configuration can select 1–120 seconds. Probe, create and cleanup have separate bounded deadlines.
- Remove the permit file to stop admission and abort the active attached job. Leave it absent through cleanup. If the launcher dies or cleanup is uncertain, the independent runtime timeout stops execution and PostgreSQL retains the slot. The audit contains the attempt ID, installation, repository, PR, head, operator ID, image and archive digests, result, timestamps and optional patch digest.
- Recovery requires all launchers for the database to be stopped, the permit removed and positive evidence that the named container `pr-fix-<attempt_id>` has been removed on the VM that owns it. If the VM cannot be reached, confirm it has been decommissioned before releasing the slot. Preserve the record by updating that exact outstanding attempt to `RECOVERED` and setting `finished_at = clock_timestamp()` in an administrator transaction. Recovery releases the global slot and preserves the consumed SHA. Disabling or rolling back the application can leave V33 and its audit records in place.

## Verification and provider boundaries

The normal Gradle suite exercises application approval gates, digest binding, PostgreSQL migrations, exact-head settlement, replay and concurrent reservations. The optional rootless host fixture tests the real container flags, bounded output, timeouts, cancellation and cleanup.

```sh
fixture_id=$(podman build --network=none --pull=never -q \
  -f src/test/resources/fix-worker/Containerfile src/test/resources/fix-worker)
FIX_WORKER_HOST_CANARY=synthetic FIX_WORKER_TEST_IMAGE="sha256:${fixture_id#sha256:}" \
  ./gradlew test --rerun-tasks --tests '*PodmanFixWorkerTest'
```

Preload the test base image locally before the fixture build. Local verification used Podman 6.2.1 with SELinux. The packaged command denied a missing permit, created a mode 0600 patch with a matching audit hash and rejected a replay using a disposable PostgreSQL 17 database. A detached synthetic container configured with a two-second native deadline exited in approximately 2.1 seconds. AppArmor, production images and provider integrations remain unverified.

Native Codex, Claude Code and provider API calls require separately qualified integrations. The shipped worker is offline and has no provider accounting or entitlement dependency. Automated CI diagnosis, applying and verifying patch contents, GitHub publication, pushes and merge approvals are separate workflows.
