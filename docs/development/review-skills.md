# Review skill registry contracts

[Issue #55](https://github.com/stevdrey/pr-review-orchestrator/issues/55) implements the internal model and exact version lookup in [ADR 0017](../adr/0017-versioned-review-skills.md). There is no registry backend, runtime probe, upload or execution path to enable. The existing [repository guidance](repository-review-guidance.md) continues to send only approved advisory excerpts.

## From an approved source to a resolved revision

1. A trusted operator registers a source through `SkillRegistry.register` for one installation and repository. Registration is idempotent. Only the trusted registration and its allowlist can assign trust, allowed modes and provider mappings. A skill file, PR or model output cannot grant itself those rights.
2. `SkillRegistry.discover` returns a complete `SkillCatalog` for the supplied PR and exact base and head. A source adapter verifies the origin, immutable version and content before returning descriptors. An empty catalog means a successful read with no skills. A failed read must fail the whole discovery.
3. A trusted `SkillCapabilityProbe` reports the modes and isolation verified for the configured account, scope, provider and runtime. An unknown or unsupported combination cannot enable a mode. Refresh evidence if the binding changes.
4. `SkillCatalog.resolve` takes a specific key, target, mode and probe result. It returns a `ResolvedSkill` holding the review, original descriptor and runtime evidence. Only the hosted mode exposes a selected `hostedReference()`. Local and hosted modes both require verified isolation. Resolution runs no tools and produces no clean verdict.

### Identity and provenance

The key pairs the [issue #34](https://github.com/stevdrey/pr-review-orchestrator/issues/34) ID grammar with an explicit version. IDs have up to 64 lowercase ASCII letters or digits in hyphen-separated segments. Logical versions and hosted versions are independent, case-sensitive tokens. The model rejects `latest`, `default` and `HEAD` in any case. Adapters must check any other provider-specific aliases and verify that the supplied version actually identifies immutable content.

| Origin | Required evidence | Allowed use |
| --- | --- | --- |
| `Catalog` | Operator-managed catalog name, exact release and digest of the approved artifact | Only declared modes. Each hosted mapping must identify the same approved content. |
| `RepositoryBase` | Authorized destination pair and base SHA. Reuse `ReviewGuidanceSource` for the regular file at `.agents/skills/<id>/SKILL.md`. Use the full base SHA as the logical version when no independent immutable release exists. | Advisory text only, subject to existing redaction, bounds and exact egress approval. PR edits cannot replace the base file. |
| `Hosted` | One provider and runtime with a verified provider skill ID, concrete version and corresponding artifact digest | Only that target's hosted reference. No implied permission to upload, copy or run it elsewhere. |

Use `ReviewSkill.verifyContent` on the original bytes before any transformation. For a single file the digest covers every byte, including line endings. For a bundle it must cover the complete approved artifact including auxiliary files. A future directory adapter must specify reproducible packaging and verify the staged files before it can claim support. A hosted adapter needs verified content or a trusted upload record binding that artifact digest to the exact provider version. When neither is available, deny discovery. Hashing the ID, the Git object name or the redacted excerpt would identify different data.

## Persistence and failures

The registry adapter owns authorized source registrations, immutable revisions and their target mappings. Enforce uniqueness by installation, repository, skill ID and logical version across writes. Require a new revision for any changed origin, metadata, digest or mapping. Within one review, distinct keys can refer to the same base file or pinned hosted artifact only if their digests agree. Multiple versions of a logical ID may coexist. Exact lookup never picks the first or newest version by convention.

The future review journal must bind the selected pins, source, target, mode, policy version, reason and outcome to the existing request, head visit and base/head evidence. Preserve that snapshot on replay and recheck live authorization, policy, SHA, isolation and budget before any effect. Keep full bodies and secrets out of storage and logs. The V32 `deep_guidance` column continues to describe sent excerpts. Its selection algorithm version and excerpt digest are separate from the artifact version and digest.

Report `SkillFailure.Code` without remote bodies or nested causes. Keep existing installation authorization failures distinct. The registry adapter translates malformed external input into `INVALID_DESCRIPTOR` at the boundary.

| Codes | Meaning and response |
| --- | --- |
| `SOURCE_DENIED`, `INVALID_DESCRIPTOR`, `DIGEST_MISMATCH` | Reject the source and inspect its authorization, metadata or content pin. |
| `SOURCE_UNAVAILABLE` | No complete snapshot. Only a bounded read retry under the existing policy is appropriate. |
| `DUPLICATE_SKILL`, `VERSION_CONFLICT` | The same key appeared twice, or immutable evidence disagrees. Correct the source configuration. Repeated path matches in #34 still deduplicate normally. |
| `VERSION_NOT_FOUND`, `MAPPING_MISSING`, `MODE_DENIED` | The exact revision, mapping or permission is absent. Stop without substitution. |
| `CAPABILITY_UNVERIFIED`, `UNSUPPORTED_CAPABILITY` | Probe evidence is missing or mismatched, or the runtime lacks the requested mode or isolation. Keep the action disabled. |

## Provider evidence and limits

The following checks used published request models and documentation. Neither provider SDK is a project dependency. No live provider calls were made for this change.

| Interface inspected | Portability implication |
| --- | --- |
| [OpenAI Responses v1](https://developers.openai.com/api/docs/guides/tools-skills) and OpenAI Java 5.13.0 [SkillReference](https://github.com/openai/openai-java/blob/v5.13.0/openai-java-core/src/main/kotlin/com/openai/models/responses/SkillReference.kt) and [LocalSkill](https://github.com/openai/openai-java/blob/v5.13.0/openai-java-core/src/main/kotlin/com/openai/models/responses/LocalSkill.kt) | Hosted shell can reference an uploaded ID and explicit version. Omitting the version permits a mutable default. Local shell uses files in the runtime. The [existing deep-review adapter](openai-deep-review.md) sends an empty tools list over HTTP. The native Codex review trigger has no verified attachment channel. |
| [Claude Messages v1](https://platform.claude.com/docs/en/build-with-claude/skills-guide) with the documented `anthropic-version: 2026-10-21` and [Anthropic Java 2.59.0 SkillParams](https://github.com/anthropics/anthropic-sdk-java/blob/v2.59.0/anthropic-java-core/src/main/kotlin/com/anthropic/models/messages/SkillParams.kt) | Container skills require code execution. The adapter must verify the provider-specific type, ID and version. Custom versions can be opaque strings. The [Agent SDK](https://code.claude.com/docs/en/agent-sdk/skills) discovers local files through configuration. The [Claude spike](../spikes/issue-32-claude-code-review.md) used offline review fixtures. |

[Issue #56](https://github.com/stevdrey/pr-review-orchestrator/issues/56) owns live compatibility, entitlement and cost verification. [EPIC 9](https://github.com/stevdrey/pr-review-orchestrator/issues/53) tracks source adapters and policy selection (#57–58), attachment and sandbox enforcement (#59–61), durable audit and end-to-end verification (#62–63).

## Local verification

Run the focused suites with the [verified JDK](../security/java-runtime.md).

```sh
./gradlew --offline test --tests '*ReviewSkillTest' --tests '*SkillCatalogTest' --tests '*RepositoryReviewGuidanceTest' --tests '*GitHubReviewGuidanceSourceTest'
```

The focused run passed 30 model and resolution cases and 25 existing guidance cases. Fixtures cover immutable snapshots, exact content hashing, duplicate and conflicting revisions, foreign origins, mismatched probes and unsupported modes. They use synthetic capabilities.

On 2027-01-01, `./gradlew --offline clean build` on Temurin 27.0.1.1+4 passed 977 tests with zero failures. Three optional Podman tests and the packaged CI repair canary were disabled. `python3 -B ops/ci/verify_database.py` confirmed all 32 mandatory PostgreSQL cases.
