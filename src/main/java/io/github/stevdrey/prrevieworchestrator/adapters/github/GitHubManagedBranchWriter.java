package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch.Advance;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import java.net.URI;
import java.time.Clock;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;

final class GitHubManagedBranchWriter {
    private final ManagedReviewBranch branch;
    private final RepositoryScope scope;
    private final GitHubInstallationTokens tokens;
    private final GitHubReviewExchange transport;
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    GitHubManagedBranchWriter(ManagedReviewBranch branch, RepositoryScope scope, GitHubInstallationTokens tokens,
            Clock clock, URI api) {
        if (branch.repositoryId() != scope.repositoryId()) throw new IllegalArgumentException("Wrong writer repository");
        this.branch = branch;
        this.scope = scope;
        this.tokens = tokens;
        this.clock = clock;
        this.transport = new GitHubReviewExchange(api);
    }

    void advance(Advance command, Runnable beforeSend) {
        var token = tokens.issueForManagedBranch(scope);
        try {
            String path = "repos/" + token.repository() + "/git/ref/heads/" + branch.name();
            String updatePath = "repos/" + token.repository() + "/git/refs/heads/" + branch.name();
            var current = transport.exchange(token, path, "GET", null);
            if (!matches(current, command.expectedHead())) throw new ReviewRequestFailure(STALE_HEAD);
            // Only send a fast-forward GitHub can apply; a diverged target would be rejected after the send.
            var comparison = transport.exchange(token, "repos/" + token.repository() + "/compare/"
                    + command.expectedHead() + "..." + command.nextHead() + "?per_page=1", "GET", null);
            if (!"ahead".equals(comparison.path("status").asString())
                    || !comparison.path("behind_by").isIntegralNumber() || comparison.path("behind_by").longValue() != 0) {
                throw new ReviewRequestFailure(POLICY_DENIED);
            }
            String payload = json.writeValueAsString(Map.of("sha", command.nextHead(), "force", false));
            tokens.requireUsable(scope, token);
            if (!token.expiresAt().isAfter(clock.instant().plus(GitHubReviewExchange.DEADLINE))) {
                throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
            }
            beforeSend.run();
            var updated = transport.exchange(token, updatePath, "PATCH", payload);
            if (!matches(updated, command.nextHead())
                    || !matches(transport.exchange(token, path, "GET", null), command.nextHead())) {
                throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            }
        } finally {
            tokens.revoke(token);
        }
    }

    void confirmApplied(Advance command) {
        var token = tokens.issueForManagedBranchRead(scope);
        try {
            String path = "repos/" + token.repository() + "/git/ref/heads/" + branch.name();
            if (!matches(transport.exchange(token, path, "GET", null), command.nextHead())) {
                throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            }
        } finally {
            tokens.revoke(token);
        }
    }

    private boolean matches(JsonNode ref, String sha) {
        return branch.ref().equals(ref.path("ref").asString())
                && "commit".equals(ref.path("object").path("type").asString())
                && sha.equals(ref.path("object").path("sha").asString());
    }
}
