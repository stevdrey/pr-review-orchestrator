package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Item;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Status;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationGateway;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;

final class GitHubFindingReviews implements FindingPublicationGateway {
    private static final int REVIEW_BODY_LIMIT = 60_000;
    private static final String MARKER = "<!-- pr-review-orchestrator:findings:v1 -->";
    private final GitHubInstallationTokens tokens;
    private final Clock clock;
    private final GitHubReviewExchange transport;
    private final ManagedReviewBranch managedBranch;
    private final String botLogin;
    private final GitHubChangedLines patches = new GitHubChangedLines();
    private final JsonMapper json = JsonMapper.builder().build();

    GitHubFindingReviews(GitHubInstallationTokens tokens, Clock clock, String botLogin, ManagedReviewBranch branch) {
        this(tokens, clock, botLogin, URI.create("https://api.github.com/"), branch);
    }

    GitHubFindingReviews(GitHubInstallationTokens tokens, Clock clock, String botLogin, URI api,
            ManagedReviewBranch branch) {
        this.tokens = tokens;
        this.clock = clock;
        this.transport = new GitHubReviewExchange(api);
        this.managedBranch = branch;
        if (!botLogin.matches("[a-zA-Z0-9-]{1,100}\\[bot\\]")) {
            throw new IllegalArgumentException("A GitHub App bot login is required for finding publication");
        }
        this.botLogin = botLogin;
    }

    @Override
    public Receipt publish(UUID requestId, DeepReview.Input input, List<Item> findings, Runnable beforeSend) {
        var scope = input.pr().scope();
        var token = tokens.issueForFindingPublication(scope);
        try {
            String path = "repos/" + token.repository() + "/pulls/" + input.pr().number();
            requireCurrent(input, transport.exchange(token, path, "GET", null));
            var requested = findings.stream().map(item -> item.finding().location()).filter(location -> location != null)
                    .map(DeepReview.Location::path).collect(Collectors.toSet());
            // One bounded page. Missing files or unverifiable patches have no inline coordinates.
            // Encoding happens before the last revision read.
            Map<DeepReview.Location, String> lines = Map.of();
            if (!requested.isEmpty()) {
                try {
                    lines = changedLines(transport.exchange(token, path + "/files?per_page=100&page=1", "GET", null),
                            requested);
                } catch (ReviewRequestFailure unreadable) {
                    // Too large, slow or malformed: place every finding in the general body instead.
                    lines = Map.of();
                }
            }
            String body = reviewBody(requestId, input, findings, lines);
            requireCurrent(input, transport.exchange(token, path, "GET", null));
            tokens.requireUsable(scope, token);
            if (!token.expiresAt().isAfter(clock.instant().plus(GitHubReviewExchange.DEADLINE))) throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
            beforeSend.run();
            var review = transport.exchange(token, path + "/reviews", "POST", body);
            long reviewId = id(review.path("id"));
            if (reviewId <= 0 || !"COMMENTED".equals(review.path("state").asString())
                    || !input.headSha().equals(review.path("commit_id").asString())
                    || !review.path("body").asString().startsWith(publicationHeader(input.headSha(), requestId))
                    || !"Bot".equals(review.path("user").path("type").asString())
                    || !botLogin.equalsIgnoreCase(review.path("user").path("login").asString())) {
                throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            }
            JsonNode after = null;
            try {
                after = transport.exchange(token, path, "GET", null);
                requireCurrent(input, after);
                return new Receipt(Status.PUBLISHED, reviewId);
            } catch (ReviewRequestFailure unconfirmed) {
                // requireCurrent checks identity and the managed ref before SHAs, so STALE_HEAD with the
                // reviewed head still in place means only the base moved.
                boolean headConfirmed = unconfirmed.code() == STALE_HEAD && after != null
                        && input.headSha().equals(after.path("head").path("sha").asString());
                return new Receipt(headConfirmed ? Status.BASE_UNCONFIRMED : Status.HEAD_UNCONFIRMED, reviewId);
            }
        } finally {
            tokens.revoke(token);
        }
    }

    private Map<DeepReview.Location, String> changedLines(JsonNode files, Set<String> requested) {
        if (!files.isArray() || files.size() > 100) throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
        var matches = new HashMap<DeepReview.Location, String>();
        var seen = new HashSet<String>();
        for (var file : files) {
            String name = file.path("filename").asString();
            if (!requested.contains(name)) continue;
            if (!seen.add(name)) throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
            matches.putAll(patches.read(file, name));
        }
        return matches;
    }

    private String reviewBody(UUID requestId, DeepReview.Input input, List<Item> findings, Map<DeepReview.Location, String> lines) {
        var byLocation = new HashMap<DeepReview.Location, String>();
        for (var line : input.diff()) {
            if (line.change() != DeepReview.Change.CONTEXT) byLocation.put(line.location(), line.text());
        }
        var body = new StringBuilder(publicationHeader(input.headSha(), requestId));
        var comments = new ArrayList<Map<String, ?>>();
        var general = new StringBuilder();
        for (var item : findings) {
            var finding = item.finding();
            var location = finding.location();
            String text = "**" + finding.severity().name() + "** · Finding `" + item.id() + "`\n\n"
                    + plainText(finding.summary());
            if (location != null && lines.containsKey(location) && lines.get(location).equals(byLocation.get(location))) {
                comments.add(Map.of("path", location.path(), "side", location.side().name(), "line", location.line(), "body", text));
            } else {
                general.append("\n\n").append(text);
                if (location != null) {
                    general.append("\n\nFile: ").append(plainText(location.path()))
                            .append(" (no verified changed-line anchor).");
                }
            }
        }
        if (!general.isEmpty()) {
            body.append("\n\n### General feedback\n\nAddress the findings below or reply in the PR conversation")
                    .append(" with the finding ID and your proposed fix or disposition.").append(general);
        }
        if (body.length() > REVIEW_BODY_LIMIT) throw new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
        return json.writeValueAsString(Map.of(
                "commit_id", input.headSha(), "event", "COMMENT", "body", body.toString(), "comments", comments));
    }

    static String reviewHeader(String sha) {
        return MARKER + "\n\nReview findings for commit `" + sha + "`.";
    }

    private String publicationHeader(String sha, UUID requestId) {
        return reviewHeader(sha) + "\n<!-- review-request: " + requestId + " -->";
    }

    static boolean isInlineOnlyHeader(String sha, String body) {
        String header = reviewHeader(sha);
        if (header.equals(body)) return true; // Historical, pre-coordination format.
        return body.startsWith(header)
                && body.substring(header.length()).matches(
                    "\n<!-- review-request: [0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12} -->");
    }

    // Provider text is plain prose. Encode Markdown punctuation, mentions, links and HTML as text.
    private String plainText(String text) {
        var encoded = new StringBuilder();
        text.codePoints().forEach(c -> {
            if (Character.isWhitespace(c) || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                encoded.append(' ');
            } else if (c > 127 || Character.isLetterOrDigit(c)) {
                encoded.appendCodePoint(c);
            } else {
                encoded.append("&#").append(c).append(';');
            }
        });
        return encoded.toString();
    }

    private void requireCurrent(DeepReview.Input input, JsonNode pr) {
        if (id(pr.path("base").path("repo").path("id")) != input.pr().scope().repositoryId()
                || id(pr.path("number")) != input.pr().number() || !pr.path("state").isString()
                || !pr.path("draft").isBoolean() || !pr.path("locked").isBoolean()
                || !pr.path("head").path("sha").isString() || !pr.path("base").path("sha").isString()) {
            throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
        }
        if (managedBranch.repositoryId() != input.pr().scope().repositoryId()
                || id(pr.path("head").path("repo").path("id")) != managedBranch.repositoryId()
                || !managedBranch.name().equals(pr.path("head").path("ref").asString())) {
            throw new ReviewRequestFailure(POLICY_DENIED);
        }
        if (!input.headSha().equals(pr.path("head").path("sha").asString())
                || !input.baseSha().equals(pr.path("base").path("sha").asString())) {
            throw new ReviewRequestFailure(STALE_HEAD);
        }
        if (!"open".equals(pr.path("state").asString()) || pr.path("draft").asBoolean() || pr.path("locked").asBoolean()) {
            throw new ReviewRequestFailure(PR_NOT_READY);
        }
    }

    private long id(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : -1;
    }

}
