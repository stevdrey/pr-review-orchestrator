# ADR 0011: Base-pinned repository review guidance

**Status:** Accepted for the opt-in deep-review path

**Date:** 2026-12-01

## Context

Repository conventions improve deep review. The PR being reviewed can change its own instructions, and even committed guidance can include sensitive or adversarial text. [Issue #34](https://github.com/stevdrey/pr-review-orchestrator/issues/34) needs reproducible selection and source attribution within the existing provider and approval boundaries.

## Decision

Use a provider-neutral guidance source and deterministic selection at the destination repository's reviewed base commit. Scope GitHub reads to one repository and Contents read. Classify repository guidance as advisory data and keep the deployment's fixed prompt and Java policies authoritative. Require approval for the exact redacted excerpts, apply a separate context bound, and commit metadata-only provenance with the existing one-shot provider claim.

## Consequences

The base SHA identifies the selection inputs. PR edits to guidance take effect for later reviews once they become part of the base. A repository can declare which skills apply with a base-committed path map. Review availability depends on bounded GitHub reads and approval for newly selected text. PostgreSQL retains the evidence under the same request ID and provider budget rules. The source needs no GitHub write permission. Operators can disable the deep-review adapter and retain request, provenance and accounting records.

## Alternatives

Loading instructions from the PR head would let revisions influence the instructions for their own review. Expanding every repository skill would transfer more data and consume more review context. Running skills as programs would introduce an execution and authorization boundary unrelated to deep review.

## Verification

Verify source identity, deterministic selection, egress denial on missing approval, bounded redaction, and one-shot audit durability. See the [selection and rollout contract](../development/repository-review-guidance.md).
