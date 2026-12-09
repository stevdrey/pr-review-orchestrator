# ADR 0012 — Execute fix proposals in a disposable offline worker

**Status** Accepted for the opt-in local operator path in [issue #35](https://github.com/stevdrey/pr-review-orchestrator/issues/35).

**Date** 2026-12-08

## Context

A PR can contain arbitrary code, including build scripts. A fix runner needs source and a writable workspace. The GitHub writer, review providers and control plane hold credentials and have higher privileges.

## Decision

Run the worker on a dedicated Linux VM with rootless Podman, cgroup v2, seccomp and an enabled host security module. The operator command uses a scoped database login, a deployment allowlist and a live, exact-head admission check. Operators supply an archive they exported from the approved SHA and specify its digest. The container runs a fixed entry point in a locally approved immutable image. An input pipe carries the archive to the worker. A bounded output pipe carries a proposed patch back.

Apply a private network namespace with loopback only, private PID and user namespaces, an unprivileged UID, no capabilities, no new privileges, a read-only root, bounded tmpfs mounts and cgroup limits. Exclude inherited credentials, image environment variables, host volume mounts, OCI hooks and automatic image pulls. Podman enforces an independent runtime deadline. An operator can remove the local permit file to stop admission and cancel an attached job.

PostgreSQL records the permit before launch, limits execution to one active attempt per deployment database and consumes the installation/repository/PR/head key once. Uncertain cleanup retains the slot. Settlement checks the local head and authority before releasing a patch. Application of a patch and any GitHub write require a separate authorized workflow.

The operator and recovery database roles are specified in [ADR 0013](0013-fix-worker-database-roles.md).

## Consequences

The worker connection carries no GitHub App, user OAuth, OpenAI or Claude credentials. A trusted operator handles archive provenance and image review. The VM and OCI stack remain part of the trust boundary against hostile code. Images must bundle any dependencies needed offline. PostgreSQL retains metadata and hashes. The private output file is untrusted and can contain source from the input.

## Alternatives

Running fixes in the orchestration JVM or in a host checkout gives untrusted code access to the control plane. Remotely hosted coding agents would need a separately verified no-egress, scope, accounting and approval contract. The worker port keeps that integration separate.

## Verification

Exercise approval and revocation, source digest mismatch, simultaneous claims, replay and uncertain cleanup with synthetic input. Qualify the runtime with a container fixture that checks identity, network interfaces, mount flags, seccomp and cgroup values, plus proposal streaming, output overflow, cancellation and removal. See the [operator and verification guide](../development/fix-worker.md).
