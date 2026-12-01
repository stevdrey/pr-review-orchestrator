package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.REMOTE_REJECTED;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.REMOTE_UNAVAILABLE;

/** Bounded, single-request JSON transport for review and managed ref operations. */
final class GitHubReviewExchange {
    static final Duration DEADLINE = Duration.ofSeconds(4);
    private static final int RESPONSE_LIMIT = 2 * 1024 * 1024;
    private final URI api;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(DEADLINE).followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    GitHubReviewExchange(URI api) {
        this.api = api;
    }

    JsonNode exchange(InstallationToken token, String path, String method, String body) {
        var request = HttpRequest.newBuilder(api.resolve(path)).timeout(DEADLINE)
                .header("Authorization", token.authorizationHeader())
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2026-03-10")
                .header("Cache-Control", "no-cache");
        if (body != null) {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        var exchange = http.sendAsync(request.build(), info -> info.statusCode() == 200
                ? new GitHubInstallationTokens.BoundedBody(RESPONSE_LIMIT)
                : HttpResponse.BodySubscribers.replacing(""));
        boolean rejected = false;
        try {
            var response = exchange.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 200) return json.readTree(response.body());
            // A definitive client error on a write proves GitHub did not apply it.
            int status = response.statusCode();
            rejected = body != null && status >= 400 && status < 500 && status != 408;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Never expose raw request or response diagnostics.
        } finally {
            exchange.cancel(true);
        }
        throw new ReviewRequestFailure(rejected ? REMOTE_REJECTED : REMOTE_UNAVAILABLE);
    }
}
