# Repository review guidance

[Issue #34](https://github.com/stevdrey/pr-review-orchestrator/issues/34) adds repository guidance to the opt-in OpenAI Responses deep-review path. The adapter reads the destination repository at the exact base SHA of the approved PR input. An installation token is scoped to that repository with Contents read and Metadata read. The GitHub adapter checks the commit and tree IDs and verifies each selected blob against its Git object hash. Symlinks, submodules and entries with unrecognized modes are excluded. It follows neither links in Markdown nor external resources referenced by a skill.

## Selection

The changed path set comes from added and removed diff lines. Unchanged context lines do not select guidance. Paths and skill names are case-sensitive.

1. Include root `AGENTS.md` and each ancestor directory's `AGENTS.md` for a changed path. Deduplicate paths and present them from shallowest to deepest, then lexically. The AGENTS budget is filled from the deepest file first.
2. Consider `docs/adr/NNNN-slug.md`, filling the budget from the newest number and presenting selected documents in lexical order. A document is selected if its header, above the first level-two heading, contains exactly one bold `Status` line and its status is `Accepted`. The colon is optional. A qualifier such as `Accepted for the isolated pilot` is allowed and stays in the advisory text.
3. Read the optional `.github/review-skills.json` as a JSON array of up to 32 rules. Each rule has exactly `prefix` and `skill` string fields. An empty prefix matches all changed paths. Any other prefix matches an exact path or a directory followed by a slash. A skill name consists of lower-case letters or digits in hyphen-separated segments, up to 64 characters. The matched rules select regular `.agents/skills/<skill>/SKILL.md` files. Deduplicate and order by skill name. For a working example, see the [repository's skill map](../../.github/review-skills.json).

Only the base tree supplies paths and document contents. Edits to instructions or the skill map in the PR are ordinary diff evidence. Reversing the input line order produces the same guidance and provenance for a given base and changed path set.

Within repository advice, the prompt places applicable accepted ADRs ahead of AGENTS and AGENTS ahead of skill advice. An AGENTS file applies to its directory and descendants, with the closest applicable file taking precedence.

## Bounds and failure behavior

| Boundary | Limit |
| --- | --- |
| GitHub reads | 15 seconds across commit, tree and blob reads after token issuance, at most four seconds per response |
| Recursive tree response | 2 MiB and GitHub must report it complete. Otherwise the adapter reads only the root, the changed paths' ancestor directories, `docs/adr` and `.github` without recursion, plus the complete `.agents/skills` subtree. Overlapping listings may agree on a path, blob SHA and size. Conflicts and duplicate paths within one response reject the snapshot |
| Candidates | 32 combined AGENTS and matched skill paths. ADR reads, accepted or not, share the remaining allowance |
| Source file or skill map | 16,384 UTF-8 bytes |
| Sent guidance text | At most 4,096 bytes per document. Category budgets are 4,096 bytes for AGENTS, 12,288 for ADRs and 4,096 for skills |
| Existing review input and request | 48,000 bytes for diff text, paths and caller context before serialization, 350,000 bytes for the complete serialized Responses request |

Redaction precedes excerpting. Excerpts stop at a UTF-8 boundary. Each category uses its own budget in priority order. A document whose excerpt does not fit the remaining budget is omitted rather than truncated. A malformed skill map, a missing selected skill, or an oversized source that must be read requires human intervention. Incomplete GitHub snapshots, invalid blobs and unavailable reads prevent provider dispatch. Token issuance and expiry failures produce the sanitized `REMOTE_UNAVAILABLE` outcome, while repository authorization errors retain their own result. A repository with no applicable guidance can proceed with an empty bundle.

## Trust and approval

The deployment must supply the existing `DeepReviewAuthority` and a guidance source. The GitHub App supplies the default source when enabled. The authority approves the input before GitHub guidance acquisition. It must explicitly approve the exact sanitized guidance for the same PR, actor, base and billing project. Approval for a nonempty bundle is denied by default and is checked again under the send fence. The existing Java gates control authorization, baseline eligibility, budget, SHA freshness and publication. The provider gets fixed review instructions and structured, advisory repository text. The diff and caller context are untrusted data. No model tools or skill execution are available. Model findings may still be influenced by repository text and must satisfy the existing structured-output and exact-diff evidence checks.

The adapter masks recognized credential formats, the configured OpenAI API key, private-key blocks, and values bound to recognized names such as `AWS_SECRET_ACCESS_KEY`. File paths select the source or configuration rules. For path-free mappings and arrays, the detector also checks for source-string escapes and JavaScript template literals.

For source code, the detector follows a named value over the contiguous lines available to it. The same continuation scan handles ordinary assignments, compound assignments and object properties, including values that start on the next line or extend past the first operand. A reference on the first line can still be followed by a concatenation or method chain across blank lines and comments. Complete expressions made of recognized runtime references remain available as evidence, including expressions that omit a semicolon. An object property ends at its separator, so a sibling on the same line is checked independently. A recognized type annotation ending at a declaration terminator has no initializer. Incomplete initializers and multiline literals identify sensitive blocks. The source scan recognizes typed declarations and prefixed Python triple-quoted strings. It skips source comments and JavaScript regular-expression literals in recognized expression positions, and treats member names such as `metrics.return` as identifiers.

For configuration, named values are sensitive even when their text resembles a runtime reference. This includes deferred values in flow mappings, quoted scalars with YAML anchors or tags, YAML block markers, and punctuation in dotenv values. For YAML plain scalars, the detector skips blank lines and uses the mapping key column to distinguish a continuation from a sibling entry. It skips ordinary quoted keys and values before checking the next entry in an inline mapping.

A sensitive block masks the associated guidance document or the affected file's diff lines. The adapter uses the patch to reconstruct old-side coordinates for unchanged diff context. An unsafe diff path or a diff with every changed line hidden requires human review before dispatch. If any changed line is hidden, an empty provider result is incomplete. Inline and general finding evidence must match an exact excerpt of a retained diff line. The adapter checks the full line in its file context and checks the excerpt for recognizable credential formats. Redaction is a defense-in-depth heuristic. Before dispatch, the trusted authority independently verifies the exact input and sanitized guidance for secret-free egress to the approved destination and billing scope.

## Audit and verification

Migration V32 adds `review_requests.deep_guidance`. The one-shot claim commits a metadata-only entry before the provider effect, with the base SHA, selection version and the ordered path, blob SHA, sent excerpt SHA-256, byte count, and redaction and truncation flags for each document. Join the request ID to `provider_usage_attempts.invocation_id` to distinguish prepared attempts that never sent from completed or uncertain attempts. Historical request rows have a null value. Raw document text and secret values are excluded from the audit trail.

Run `./gradlew --offline test --tests '*RepositoryReviewGuidanceTest' --tests '*ReviewPromptRedactionTest' --tests '*GitHubReviewGuidanceSourceTest' --tests '*OpenAiDeepReviewIntegrationTest'` with JDK 27 and Docker. The fixtures cover deterministic selection, immutable source reads, prompt separation, secret masking, exact guidance approval and provenance committed before a loopback POST.

The clean build passed 610 tests. After extending support to both ADR status formats used in the repository, assembly and 96 targeted tests passed, including the Claude replay contract. The loopback test observed a 4,096-byte redacted excerpt and confirmed that its exact SHA-256 was visible in PostgreSQL before the response was released.

After the follow-up fixes for credential masking and replay, `./gradlew --offline clean build` passed 627 tests. The regression fixtures cover AWS credential names, token acquisition code as review evidence, and persisted outcomes when guidance is unavailable, including a concurrent admission.

The next clean build passed 643 tests after adding coverage for base correlation during a concurrent replay, multiline source expressions and credential values, and sanitized token issuance failures. After tightening inline YAML detection to preserve source object expressions, assembly and 110 targeted tests passed.

The clean build passed 656 tests after the follow-up that validates provenance after reading a terminal outcome. The integration test settles the winning attempt between the replay's reads and checks both matching and mismatched bases. The loopback prompt test checks that synthetic multiline values are absent from the diff, context and guidance while simple Python and TypeScript credential references remain visible.

`./gradlew --offline --no-daemon clean build` passed 663 tests after the inline YAML follow-up. The unit fixtures cover a continuation after an earlier closed value, escaped double quotes, doubled single quotes and literal backslashes. The loopback test checks that the later value's continuation is absent from the provider request.

The clean build passed 671 tests after the quote-context follow-up. Both new regression fixtures failed with the earlier filter. The loopback test confirms that the JavaScript continuation and the YAML value following an ordinary quoted field are absent from the provider request.

The clean build passed 682 tests with two Gradle test forks after adding coverage for JavaScript comments and regular expressions, YAML plain scalars and anchors, and quoted YAML keys in path-free text. Eight new assertions reproduced regressions in the earlier filter. The loopback test confirmed that the synthetic continuations were absent from the provider request.

The clean build passed 688 tests with two Gradle test forks after the member-division and anchored-credential fixes. Four new fixtures reproduced failures in the earlier filter. The loopback test confirms that the credentials after `metrics.return / samples` and after a YAML anchor are absent from the provider request.

The clean build at `d9134e2` passed 837 tests with JDK 27, disposable PostgreSQL and two Gradle test forks capped at 384 MiB each. The loopback regressions checked preservation of a TypeScript type annotation, a Java comment and a JavaScript sibling property in the diff and guidance. [Java CI at `d9134e2`](https://github.com/stevdrey/pr-review-orchestrator/actions/runs/47627258512).

The feature is wired into OpenAI Responses deep review. Native Codex GitHub reviews expose no verified integration for sending these excerpts. Claude Code remains a spike. Before production activation, a separately authorized synthetic pilot must verify scoped GitHub permissions, provider egress, finding quality under adversarial guidance and billing reconciliation.
