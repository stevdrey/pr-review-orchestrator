package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.ports.PullRequestHead;
import java.net.URI;

/** The installation response supplies the repository name. Never follow a user-provided URL. */
final class GitHubPullRequestHead implements PullRequestHead {
    private final GitHubInstallationTokens tokens;
    private final GitHubReviewExchange transport;

    GitHubPullRequestHead(GitHubInstallationTokens tokens, URI api) {
        this.tokens = tokens;
        this.transport = new GitHubReviewExchange(api);
    }

    @Override
    public Head current(PullRequestId pr) {
        var token = tokens.issueNamedPullRequestsRead(pr.scope());
        try {
            tokens.requireUsable(pr.scope(), token);
            var pull = transport.exchange(token, "repos/" + token.repository() + "/pulls/" + pr.number(), "GET", null);
            var id = pull.path("base").path("repo").path("id");
            var number = pull.path("number");
            var state = pull.path("state");
            var draft = pull.path("draft");
            var sha = pull.path("head").path("sha");
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() != pr.scope().repositoryId()
                    || !number.isIntegralNumber() || !number.canConvertToInt() || number.asInt() != pr.number()
                    || !state.isString() || !("open".equals(state.asString()) || "closed".equals(state.asString()))
                    || !draft.isBoolean() || !sha.isString()
                    || !pull.path("locked").isBoolean() || pull.path("locked").asBoolean()) {
                throw new IllegalStateException();
            }
            return new Head(pr, sha.asString(), "open".equals(state.asString()), draft.asBoolean());
        } finally {
            tokens.revoke(token);
        }
    }
}
