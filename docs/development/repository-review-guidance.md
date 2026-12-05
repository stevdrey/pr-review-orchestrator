# Repository review guidance

[Issue #34](https://github.com/stevdrey/pr-review-orchestrator/issues/34) adds repository guidance to the opt-in OpenAI Responses deep-review path. The adapter reads the destination repository at the exact base SHA of the approved PR input. An installation token is scoped to that repository with Contents read and Metadata read. The GitHub adapter checks the commit and tree IDs and verifies each selected blob against its Git object hash. Symlinks and submodules are excluded. It follows neither links in Markdown nor external resources referenced by a skill.

## Selection

The changed path set comes from added and removed diff lines. Unchanged context lines do not select guidance. Paths and skill names are case-sensitive.

1. Include root `AGENTS.md` and each ancestor directory's `AGENTS.md` for a changed path. Deduplicate paths and order from shallowest to deepest, then lexically.
2. Consider `docs/adr/NNNN-slug.md` in lexical order. A document is selected if its header, above the first level-two heading, contains exactly one bold `Status` line and its status is `Accepted`. The colon is optional. A qualifier such as `Accepted for the isolated pilot` is allowed and stays in the advisory text.
3. Read the optional `.github/review-skills.json` as a JSON array of up to 32 rules. Each rule has exactly `prefix` and `skill` string fields. An empty prefix matches all changed paths. Any other prefix matches an exact path or a directory followed by a slash. A skill name consists of lower-case letters or digits in hyphen-separated segments, up to 64 characters. The matched rules select regular `.agents/skills/<skill>/SKILL.md` files. Deduplicate and order by skill name. For a working example, see the [repository's skill map](../../.github/review-skills.json).

Only the base tree supplies paths and document contents. Edits to instructions or the skill map in the PR are ordinary diff evidence. Reversing the input line order produces the same guidance and provenance for a given base and changed path set.

Within repository advice, the prompt places applicable accepted ADRs ahead of AGENTS and AGENTS ahead of skill advice. An AGENTS file applies to its directory and descendants, with the closest applicable file taking precedence.

## Bounds and failure behavior

| Boundary | Limit |
| --- | --- |
| GitHub reads | 15 seconds across commit, tree and blob reads after token issuance, at most four seconds per response |
| Recursive tree response | 2 MiB and GitHub must report it complete |
| Candidates | 32 combined candidate AGENTS, ADR and matched skill paths |
| Source file or skill map | 16,384 UTF-8 bytes |
| Sent guidance text | At most 4,096 bytes per document. Category budgets are 4,096 bytes for AGENTS, 12,288 for ADRs and 4,096 for skills |
| Existing review input and request | 48,000 bytes for diff text, paths and caller context before serialization, 350,000 bytes for the complete serialized Responses request |

Redaction precedes excerpting. Excerpts stop at a UTF-8 boundary. Each category uses its own budget in selection order. Files past that budget are omitted. A malformed skill map, a missing selected skill, or an oversized source that must be read requires human intervention. Incomplete GitHub snapshots, invalid blobs and unavailable reads prevent provider dispatch. Token issuance and expiry failures produce the sanitized `REMOTE_UNAVAILABLE` outcome, while repository authorization errors retain their own result. A repository with no applicable guidance can proceed with an empty bundle.

## Trust and approval

The deployment must supply the existing `DeepReviewAuthority` and a guidance source. The GitHub App supplies the default source when enabled. The authority approves the input before GitHub guidance acquisition. It must explicitly approve the exact sanitized guidance for the same PR, actor, base and billing project. Approval for a nonempty bundle is denied by default and is checked again under the send fence. The existing Java gates control authorization, baseline eligibility, budget, SHA freshness and publication. The provider gets fixed review instructions and structured, advisory repository text. The diff and caller context are untrusted data. No model tools or skill execution are available. Model findings may still be influenced by repository text and must satisfy the existing structured-output and exact-diff evidence checks.

The adapter masks recognized credential formats, quoted credentials, private-key blocks and the configured OpenAI API key. It also masks named bare credentials such as `AWS_SECRET_ACCESS_KEY`, including multi-word YAML values, inline YAML mappings and punctuation in dotenv values. The filter recognizes commented YAML block markers, open quoted values and indented configuration continuations. It recognizes triple single and double quotes in Python credential assignments, including prefixed literals. A closed triple-quoted value without a continuation masks its own line and preserves the surrounding text. A trailing concatenation operator or explicit continuation after an ordinary quoted credential also identifies a sensitive block. The source scan also recognizes named credential initializers that leave a call or parenthesized expression open at the end of a line. When a completed initializer contains a quoted argument, the filter masks the credential line and preserves surrounding lines. The source scan follows the initializer after a credential declaration with a named type, including nullable, generic, array, union and intersection forms. It scans from the start of the initializer, including expressions that begin with a runtime reference and continue into a quoted operand. An operator at the start of an adjacent line can continue an unterminated credential initializer. Complete concatenations of runtime references remain available as evidence. It skips the contents of quoted keys and ordinary values before checking later assignments in an inline mapping. The JavaScript scan skips comments and regular-expression literals in recognized expression positions. Names after member-access operators remain identifiers, including when they spell a keyword such as `return`. The YAML scan recognizes quoted values at token boundaries, including values that begin on a later line after an anchor or tag. File paths select YAML quoting or source-string escapes. For a mapping or array without a file path, the redactor also checks for JavaScript template literals and source-string continuations. Known configuration file paths keep named values masked even when the text resembles source code. Simple runtime references remain available as evidence in recognized source files, including calls without semicolons in Python and TypeScript. A split assignment to a credential name with a literal argument is treated as sensitive. Sensitive blocks and ambiguous split assignments with missing continuation mask the affected file's diff lines. An unsafe diff path sends the review to a human. Hidden lines cannot support findings. Exact evidence excerpts are checked using the retained diff line’s path for both inline and general findings. If redaction hides every changed line, the adapter requires human review before dispatch. If any changed line is hidden, an empty provider result is incomplete. Redaction is heuristic. The authority still owns verification that approved input and guidance are safe for egress.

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

The feature is wired into OpenAI Responses deep review. Native Codex GitHub reviews expose no verified integration for sending these excerpts. Claude Code remains a spike. Live provider behavior, billing, repository permissions and model adherence to adversarial prompts require separate deployment verification.
