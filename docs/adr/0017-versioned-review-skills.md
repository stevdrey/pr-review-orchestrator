# ADR 0017 — Versioned review skills across provider runtimes

**Status** Accepted for the internal Java contracts in [issue #55](https://github.com/stevdrey/pr-review-orchestrator/issues/55).

## Context

[Repository guidance](0011-repository-review-guidance.md) already selects advisory text at the destination base. [EPIC 9](https://github.com/stevdrey/pr-review-orchestrator/issues/53) needs to identify the same skill across reviews even when each runtime uses a different attachment format. A name, a mutable provider default or a digest of an excerpt cannot reproduce the artifact.

## Decision

Keep a provider-neutral catalog of immutable `ReviewSkill` revisions. Each revision binds a logical ID and version to its origin, full SHA-256 digest, trust, allowed modes and any verified hosted mappings. An operator controls source registration. Discovery verifies the artifact and the binding to each provider version. Reuse the existing base-only reader for repository skills and keep them advisory.

Resolve one exact revision and explicit mode against a scoped capability probe. Bind the resulting `ResolvedSkill` to the PR, base, head and runtime. Require verified isolation for a local directory or hosted reference. Missing mappings, mutable versions, conflicting evidence and unknown capabilities stop resolution. A policy-approved alternative would need a separate, explicit decision. Provider DTOs and entitlement checks remain in adapters under [ADR 0006](0006-provider-neutral-agents-and-events.md).

## Alternatives

| Representation | Advantage | Portability limit |
| --- | --- | --- |
| Native hosted reference | The provider can mount an existing pinned upload by ID and version. | The ID belongs to a provider and account. Even a second runtime of that provider may require a directory. Each mapping needs independent content evidence and upload approval. |
| Local directory with `SKILL.md` | The operator can inspect and hash the files and stage them in an isolated runtime. | Discovery roots, tools, scripts and permissions vary. A hosted runtime may require a separate approved upload. Hashing the Markdown alone cannot identify additional files. |
| Redacted advisory excerpt | Reuses the bounded, approved [issue #34 path](../development/repository-review-guidance.md). | An excerpt conveys advice only. It provides no native attachment or execution evidence. |

Keep all three modes explicit. The [contract and version evidence](../development/review-skills.md) show why a single provider field or a silent text fallback would misrepresent what the runtime received.

## Consequences

The registry owns scoped, immutable metadata. The review journal will own the exact selection and outcome per attempt. Retain the original pins on retry. Keep source bodies, credentials and provider responses out of the journal. Registration and resolution confer no permission to send code, upload an artifact, run a tool or merge a PR. The existing authorization, freshness, budget and human approval gates still apply.

This increment adds no GitHub permissions, storage migration, provider calls or cost. Adapters, probes and durable audit remain separate work. To roll back, remove the unused contracts and retain the shared ID grammar for repository guidance. No operator data needs conversion.

## Verification

Test immutable inputs, duplicate and conflicting pins, exact selection, cross-repository isolation, source and digest mismatch, and unsupported modes. [Issue #56](https://github.com/stevdrey/pr-review-orchestrator/issues/56) must verify the deployed runtime before any adapter advertises native support.
