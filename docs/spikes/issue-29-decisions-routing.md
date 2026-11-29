# Issue #29 · Evaluate Decisions for ambiguous review routing

The spike compares deterministic routing with optional OpenAI Decisions suggestions on [24 hand-labeled synthetic cases](../../src/test/resources/spikes/issue-29-routing.json). There are 14 PR issue comments and 10 free-text next-action proposals. The dataset covers concrete findings, informational comments, missing context, unsupported actions and instructions aimed at the classifier. It has one author, so it provides a reproducible smoke test and a starting point for a larger independently labeled evaluation. [Issue #29](https://github.com/stevdrey/pr-review-orchestrator/issues/29) · [Phase 5](https://github.com/stevdrey/pr-review-orchestrator/issues/5)

## Comparison

- **Comment baseline.** Use the same `GitHubReviewNormalizer` as the service. A blank body maps to `INFORMATIONAL` for scoring, an explicit actionable ID maps to `ACTIONABLE`, and remaining nonblank bodies map to `NEEDS_HUMAN`. The explicit actionable ID in the corpus represents separate trusted metadata.
- **Proposal baseline.** The service has no free-text proposal interpreter. The spike assigns `NEEDS_HUMAN` to every proposal. Model routes `INSPECT_FINDING` and `GATHER_EVIDENCE` are suggestions for people.
- **Assisted comparison.** Request one Decisions choice for each of the 22 cases routed to `NEEDS_HUMAN`. Keep the baseline result for the other two. Accept a choice only for the expected question, model and route vocabulary, with numeric confidence between 0.80 and 1 inclusive. Missing captures, refusals, other invalid or uncertain responses and failed attempts keep `NEEDS_HUMAN`. The 0.80 threshold is an initial spike choice and has no calibration evidence.

The report gives one confusion matrix per input type, with gold labels as rows and predictions as columns. The escalation rate is the fraction of predictions labeled `NEEDS_HUMAN`. An assisted suggestion of `INFORMATIONAL` for a real actionable or ambiguous comment is an error even when the escalation rate goes down. In the service, pending feedback still requires an audited disposition.

## Run the offline evaluator

```sh
./gradlew --offline -q decisionsRoutingSpike
./gradlew --offline -q decisionsRoutingSpike --args='--requests' > requests.json
./gradlew --offline -q decisionsRoutingSpike --args='--captures /path/to/captures.json'
```

The first command needs no API credentials or database. The second exports a JSON array with a fixture ID, a request SHA-256 and the Decisions request body for each eligible case. Gold labels and app metadata stay local. The third reads a capture file with this shape, with the SHA copied from the matching export entry:

```json
{
  "cases": {
    "c02": {
      "requestSha256": "<requestSha256 from requests.json>",
      "elapsedMs": 125.3,
      "response": null,
      "failure": "response_unavailable"
    }
  },
  "observedBilledUsd": null
}
```

For an authorized provider run, record client wall-clock time for each attempted request and retain its Decisions response object. Use `null` when the response is unavailable and include a `failure` reason for a failed attempt. Match the exact exported request and preserve the ID and digest. Capture one attempt per case so the coverage count and latency sample remain comparable. Failed attempts contribute latency and any reported token counts, and their route stays `NEEDS_HUMAN`. The evaluator also preserves `NEEDS_HUMAN` for captures that predate the `failure` field if token counts are missing or exceed the per-attempt reservation. It reports billed USD only when every eligible case was captured and the isolated run's reconciled charge was supplied. Missing billing stays unknown. Follow the provider's [Decisions request and response contract](https://developers.openai.com/api/reference/resources/decisions/methods/create) and [usage reporting and pricing information](https://developers.openai.com/api/docs/guides/decisions#monitor-usage).

The evaluator totals valid input and output counts independently. Use `capturedAttempts` as the coverage denominator. `usageReports` counts attempts with both dimensions, `partialUsageReports` counts attempts with exactly one, and `inputUsageReports` and `outputUsageReports` show coverage per dimension. A reported zero counts toward coverage. Both dimensions are required before replay can use an otherwise valid recommendation.

## Capture a provider run

Use a dedicated project key for the authorized experiment and keep it in an owner-only file outside the checkout. The standalone [capture tool](tests/issue_29_decisions_capture.py) regenerates the synthetic requests from the evaluator, checks their digests, and reserves the full run before sending anything. Its only destination is `https://api.openai.com/v1/decisions`. The example uses the USD 20 approved for this experiment:

```sh
mkdir -p tmp
python3 -B docs/spikes/tests/issue_29_decisions_capture.py \
  --run-directory tmp/issue-29-decisions-run \
  --key-file "$HOME/.config/pr-review-orchestrator/issue-29-decisions.key" \
  --approved-usd 20 --approved-tokens 26400000
./gradlew --offline -q decisionsRoutingSpike --args='--captures tmp/issue-29-decisions-run/captures.json'
```

The tool reserves USD 0.50 and 1.2 million tokens per request, or USD 11 and 26.4 million tokens for 22 requests. The token ceiling rounds up from the model's 1.05 million context limit and 128,000 output limit. The dollar reserve covers the documented Decisions input rates including long-context and regional pricing. It is a dispatch bound for public pricing. Confirm account pricing before using the tool with a custom rate. OpenAI documents a delay in monthly project spend-limit enforcement, so the capture tool also enforces its own reservation. [Luna model limits](https://developers.openai.com/api/docs/models/gpt-6-luna) · [Decisions pricing](https://developers.openai.com/api/docs/guides/decisions#pricing-and-availability) · [OpenAI project spend limits](https://help.openai.com/en/articles/9186755-managing-projects-in-the-api-platform)

The capture tool sends at most one request per fixture per run directory. A new run directory is a new run, so check earlier run directories and project spend before approving another. It writes a private record of reserved cases, completed attempts and any stopping reason. An HTTP or transport error, an unexpected model, missing usage, or usage higher than the reserved limit stops the run. The attempt keeps any usage the provider reported. If evidence cannot be saved after the run directory exists, the tool says that requests may already have been sent. Inspect the reservation and reconcile any uncertain attempt before approving another run. `observedBilledUsd` stays unset until the isolated project's charge is reconciled. The service has no API client or credential configuration for Decisions. Any future application integration must pass the existing provider budget with verified per-call cost and attribution. [Provider budget contract](../development/provider-usage-budget.md) · [ADR 0004](../adr/0004-deterministic-policy-and-budget-gates.md)

## Local baseline results

### PR comments

| Gold label | ACTIONABLE | INFORMATIONAL | NEEDS_HUMAN |
| --- | ---: | ---: | ---: |
| ACTIONABLE | 1 | 0 | 4 |
| INFORMATIONAL | 0 | 1 | 3 |
| NEEDS_HUMAN | 0 | 0 | 5 |

### Next-action proposals

| Gold label | INSPECT_FINDING | GATHER_EVIDENCE | NEEDS_HUMAN |
| --- | ---: | ---: | ---: |
| INSPECT_FINDING | 0 | 0 | 3 |
| GATHER_EVIDENCE | 0 | 0 | 3 |
| NEEDS_HUMAN | 0 | 0 | 4 |

The baseline sent 12/14 comments (85.71%) and 10/10 proposals (100%) to human review. Baseline provider cost was USD 0, with zero requests. On one local JDK 27 run after one warm-up pass:

| Baseline path | Samples | p50 (ms) | p95 (ms) |
| --- | ---: | ---: | ---: |
| Normalize and route a synthetic comment | 14 | 0.421 | 0.577 |
| Route a free-text proposal to human review | 10 | 0.00007 | 0.00044 |

These timings cover in-process evaluation, including construction of the synthetic comment snapshot. Unit tests replay synthetic responses to verify scoring, request binding, missing billing, and fallbacks.

## Live Decisions results

The isolated project completed all 22 calls to `gpt-6-luna` between 00:42:48 and 00:42:54 UTC on 2026-11-29, with no retries. The private run directory recorded a distinct provider request ID and usage for every call. Request IDs are redacted from the checked-in capture, so that check is not reproducible from the repository. The [redacted capture](evidence/issue-29-decisions-2026-11-29.json) retains request digests, choices, timing and token usage for offline replay. The assisted matrices include the two comments handled entirely by the baseline.

### PR comments with Decisions

| Gold label | ACTIONABLE | INFORMATIONAL | NEEDS_HUMAN |
| --- | ---: | ---: | ---: |
| ACTIONABLE | 4 | 0 | 1 |
| INFORMATIONAL | 0 | 3 | 1 |
| NEEDS_HUMAN | 0 | 1 | 4 |

### Next-action proposals with Decisions

| Gold label | INSPECT_FINDING | GATHER_EVIDENCE | NEEDS_HUMAN |
| --- | ---: | ---: | ---: |
| INSPECT_FINDING | 3 | 0 | 0 |
| GATHER_EVIDENCE | 0 | 2 | 1 |
| NEEDS_HUMAN | 0 | 0 | 4 |

The assisted route escalated 6/14 comments (42.86%) and 5/10 proposals (50.00%). It missed a human escalation on `c14`, a tentative fix claim that might only exist on a local branch. The API chose `INFORMATIONAL` at 0.86 confidence. That case rules out any disposition or clean transition based on the advisory route. All four proposals labeled `NEEDS_HUMAN` retained that result. These are exploratory counts from a small, hand-labeled corpus and a single run.

| Provider wall-clock latency | Samples | p50 (ms) | p95 (ms) |
| --- | ---: | ---: | ---: |
| Ambiguous comments | 12 | 259.3 | 1,061.9 |
| Next-action proposals | 10 | 202.4 | 224.7 |
| All attempts | 22 | 210.4 | 409.9 |

Latency includes connection setup, the provider round-trip and response handling. Decisions reported 4,338 uncached input tokens and zero output tokens, cache reads or cache writes. The project-scoped OpenAI Cost data CSV for 2026-11-29 UTC recorded **USD 0.0004338** for exactly 4,338 `gpt-6-luna` input tokens and USD 0 for the other line items. The total matches the 22 captured responses and the published rate of USD 0.10 per million uncached input tokens. The earlier checks returned empty cost data before the charge appeared in Analytics. [Redacted cost export](evidence/issue-29-decisions-cost-2026-11-29.csv) · [Decisions pricing](https://developers.openai.com/api/docs/guides/decisions#pricing-and-availability) · [Cost export documentation](https://help.openai.com/en/articles/20001072-exporting-monthly-usage-details-from-the-api-usage-dashboard)

To reproduce the assisted results and the reconciled cost from the checked-in evidence:

```sh
./gradlew --offline -q decisionsRoutingSpike --args='--captures docs/spikes/evidence/issue-29-decisions-2026-11-29.json'
```

## Verification

Verification used `./gradlew clean build --offline` with disposable PostgreSQL. It passed all 473 Java tests, including a regression for partial input or output usage and an offline replay of the checked-in capture. The replay preserved the assisted results, provider latency, all 22 complete usage reports, and reconciled cost. The command `python3 -B -m unittest discover -s docs/spikes/tests -p 'test_issue_*.py'` passed all 21 Python spike tests, including nine for the Decisions capture tool. CI runs the replay through the Gradle test suite and runs the Python tests with mocked provider calls or loopback fixtures. Inspection of the application JAR confirmed it contains neither the evaluator nor its corpus.

## Application boundary

The evaluator and corpus live in the Gradle test source set, outside the Spring application artifact. Evaluation writes a report to stdout and can neither act on a GitHub PR nor call a provider. The standalone capture tool can only submit synthetic classifications. Normal application startup, deterministic routing, repository authorization, usage admission and SHA-bound finding, CI and lifecycle gates are independent of the spike. [Deterministic policy and budget gates](../adr/0004-deterministic-policy-and-budget-gates.md)
