# Isolated fix proposals

[Issue #35](https://github.com/stevdrey/pr-review-orchestrator/issues/35) adds an opt-in operator command. It runs one approved offline image against an archive of one current PR head and saves a bounded, untrusted proposal. The normal service starts without a fix worker. See [ADR 0012](../adr/0012-ephemeral-fix-worker.md).

## Provisioning

Use a dedicated Linux worker VM and a dedicated unprivileged OS account, with rootless Podman at `/usr/bin/podman`, delegated cgroup v2 controllers, a distribution seccomp profile and SELinux or AppArmor enabled. Keep the VM free of production checkout, container registry login, GitHub and model credentials. Limit host network access to the scoped database connection and provision worker images separately.

The launcher uses Podman's built-in defaults with `CONTAINERS_CONF=/dev/null` and explicitly sets `--privileged=false`. Provision the rootless image store through the account's normal storage configuration. Review the installed runtime and storage configuration. Qualify the exact host and runtime before admitting repository code, including the effective enforcing SELinux label or AppArmor profile inside the worker.

Apply migrations through V35 using the regular migrator. The same database owner must own the worker tables and functions. Provision a dedicated CLI login and a separate administrator login for recovery. Give each login database connection and schema usage privileges plus execution rights on its functions. Keep the worker tables and the other orchestration tables under their existing owners. The CLI uses the authenticated PostgreSQL login and the configured operator ID to match the grant for the installation and repository. See [ADR 0013](../adr/0013-fix-worker-database-roles.md).

Example grants for the `public` schema, a CLI login named `pro_fix_alice` and a recovery login named `pro_fix_recovery`.

```sql
GRANT USAGE ON SCHEMA public TO pro_fix_alice, pro_fix_recovery;
GRANT EXECUTE ON FUNCTION public.fix_worker_operator_allowed(bigint, bigint, bigint),
    public.reserve_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text),
    public.finish_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text)
    TO pro_fix_alice;
GRANT EXECUTE ON FUNCTION public.recover_fix_worker_attempt(uuid) TO pro_fix_recovery;

INSERT INTO public.fix_worker_operators (installation_id, repository_id, database_role, operator_id)
VALUES (101, 1001, 'pro_fix_alice', 42);
```

If upgrading a V33 pilot, remove the permit and stop the old launchers before migration. Retire the old worker login and remove its worker-related table grants, including grants on shared control-plane tables, before switching to a dedicated function-only login. V34 and V35 revoke legacy relation and column grants on the worker tables and preserve earlier audit rows and consumed SHA keys. Outstanding V33 attempts require administrator recovery after cleanup.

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

An active installation, allowlisted repository, matching database operator, matching local head, and absence of repository holds, [owner stops](owner-controls.md) or PR holds are required. The result file is created with mode 0600 and must be a new path. Read the patch as untrusted data and verify the live PR head again before using the proposal. An audit result of `PROPOSED` attests to accepted bytes. The launcher checks the permit after settlement and again before opening the output file. If the permit is absent at either check, the command reports `DISABLED` and withholds the file. Settlement remains durable and the SHA stays consumed. Artifact I/O may also fail after the database accepts a proposal.

## Budgets, kill switch and recovery

- One active job per database and one attempt per installation/repository/PR/head SHA, including failed attempts. A busy database denies new reservations. The command never retries automatically.
- One CPU, 512 MiB memory with zero additional swap, 64 PIDs, 64 MiB workspace tmpfs, 16 MiB temporary tmpfs, 16 MiB input and 512 KiB output. The default runtime limit is 60 seconds and deployment configuration can select 1–120 seconds. Probe, create and cleanup have separate bounded deadlines.
- The launcher's attachment deadline starts before the Podman client starts. Once the deadline expires, the launcher reports `TIMED_OUT` even if a process exit was observed in the final wait. Podman independently enforces the configured limit from container startup.
- Remove the permit file to stop admission and abort the active attached job. Leave it absent through cleanup. If the launcher dies or cleanup is uncertain, the independent runtime timeout stops execution and PostgreSQL retains the slot. The audit contains the attempt ID, installation, repository, PR, head, operator ID and database login for V34 reservations, image and archive digests, result, timestamps and optional patch digest.
- Recovery requires all launchers for the database to be stopped, the permit removed and positive evidence that the named container `pr-fix-<attempt_id>` has been removed on the VM that owns it. If the VM cannot be reached, confirm it has been decommissioned before releasing the slot. The recovery login calls `recover_fix_worker_attempt(uuid)` for the exact outstanding attempt. The function returns true when it moves the attempt to `RECOVERED`, records the finish time and releases the global slot while preserving the consumed SHA. Disabling or rolling back the application can leave the schema and audit records in place. Keep earlier launchers disabled because they require direct table privileges.

## Verification and provider boundaries

The normal Gradle suite exercises application approval gates, digest binding, PostgreSQL migrations, exact-head settlement, replay and concurrent reservations. Tests also connect as separate PostgreSQL operators and a recovery administrator to verify role and attempt ownership boundaries. The optional rootless host fixture checks the real container flags, binary file integrity, successful early stdin termination, bounded output, timeouts, cancellation and cleanup.

```sh
fixture_id=$(podman build --network=none --pull=never -q \
  -f src/test/resources/fix-worker/Containerfile src/test/resources/fix-worker)
FIX_WORKER_HOST_CANARY=synthetic FIX_WORKER_TEST_IMAGE="sha256:${fixture_id#sha256:}" \
  ./gradlew test --rerun-tasks --tests '*PodmanFixWorkerTest'
```

Preload the test base image locally before the fixture build. Local verification used Podman 6.2.1 with SELinux. The packaged command denied a missing permit, created a mode 0600 patch with a matching audit hash and rejected a replay using a disposable PostgreSQL 17 database. A detached synthetic container configured with a two-second native deadline exited in approximately 2.1 seconds. AppArmor, production images and provider integrations remain unverified.

The V34 packaged-command check used a non-superuser migration owner and an operator with function execution privileges. It produced a mode 0600 patch and confirmed the operator login and patch digest in the audit.

Native Codex, Claude Code and provider API calls require separately qualified integrations. The shipped worker is offline and has no provider accounting or entitlement dependency. Use the separate [CI repair command](ci-repair.md) for operator-approved workflow diagnosis and patch verification. GitHub publication, pushes and merge approvals have their own authorization.
