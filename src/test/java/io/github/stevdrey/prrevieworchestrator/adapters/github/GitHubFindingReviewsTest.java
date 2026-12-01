package io.github.stevdrey.prrevieworchestrator.adapters.github;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.Severity;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GitHubFindingReviewsTest {
    private static final UUID REQUEST = UUID.randomUUID();
    private static final String HEAD = "a".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final String NEXT = "c".repeat(40);
    private static final String PATH = "src/Example.java";
    private static final RepositoryScope SCOPE = new RepositoryScope(101, 1001);
    private static final ManagedReviewBranch BRANCH = new ManagedReviewBranch(1001, "review/fixture");
    private static final String ROUTE = "/repos/example/project/pulls/7";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
    private static final String PATCH = """
            @@ -7,2 +9,2 @@ section
             shared
            -old behavior
            +new behavior
            """;
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger posts = new AtomicInteger();
    private final AtomicInteger revokes = new AtomicInteger();
    private final AtomicInteger guards = new AtomicInteger();
    private volatile int staleAt = Integer.MAX_VALUE;
    private volatile boolean changeBase;
    private volatile boolean advanceHeadDuringCreate;
    private volatile String remoteHead = HEAD;
    private volatile String headAtCreation;
    private volatile boolean lostReceipt;
    private volatile String patch = PATCH;
    private volatile String remoteBase = BASE;
    private volatile boolean changeBaseDuringCreate;
    private volatile boolean rejectReview;
    private volatile int filesStatus = 200;
    private volatile JsonNode payload;
    private volatile JsonNode tokenRequest;
    private HttpServer server;
    private GitHubFindingReviews publisher;

    @BeforeEach
    void setup(@TempDir Path directory) throws Exception {
        byte[] key = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded();
        Path keyFile = Files.writeString(directory.resolve("fixture.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/installations/101/access_tokens", exchange -> {
            tokenRequest = json.readTree(exchange.getRequestBody());
            respond(exchange, 201, Map.of("token", "fixture-token",
                    "expires_at", CLOCK.instant().plusSeconds(3600).toString(),
                    "repositories", List.of(Map.of("id", 1001, "full_name", "example/project")),
                    "permissions", Map.of("metadata", "read", "pull_requests", "write")));
        });
        server.createContext("/installation/token", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) revokes.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext(ROUTE, exchange -> {
            boolean stale = reads.incrementAndGet() >= staleAt;
            respond(exchange, 200, Map.of("number", 7, "state", "open", "draft", false, "locked", false,
                    "base", Map.of("sha", stale && changeBase ? NEXT : remoteBase, "repo", Map.of("id", 1001)),
                    "head", Map.of("sha", stale && !changeBase ? NEXT : remoteHead,
                            "ref", BRANCH.name(), "repo", Map.of("id", BRANCH.repositoryId()))));
        });
        server.createContext(ROUTE + "/files", exchange -> respond(exchange, filesStatus,
                List.of(Map.of("filename", PATH, "additions", 1, "deletions", 1, "patch", patch))));
        server.createContext(ROUTE + "/reviews", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) posts.incrementAndGet();
            payload = json.readTree(exchange.getRequestBody());
            if (lostReceipt) {
                exchange.close();
                return;
            }
            if (rejectReview) {
                respond(exchange, 422, Map.of("message", "Unprocessable"));
                return;
            }
            if (advanceHeadDuringCreate) remoteHead = NEXT;
            if (changeBaseDuringCreate) remoteBase = NEXT;
            headAtCreation = remoteHead;
            respond(exchange, 200, Map.of("id", 85, "state", "COMMENTED", "commit_id", payload.path("commit_id").asString(),
                    "body", payload.path("body").asString(), "user", Map.of("type", "Bot", "login", "fixture[bot]")));
        });
        server.start();
        var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var authorization = new RepositoryAuthorization(Set.of(SCOPE), scope -> true);
        var tokens = new GitHubInstallationTokens(authorization, new GitHubAppJwt("Iv1.fixture", keyFile, CLOCK), CLOCK, api);
        publisher = new GitHubFindingReviews(tokens, CLOCK, "fixture[bot]", api, BRANCH);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void publishesExactLeftAndRightLinesWithStableIdsAndActionableGeneralFeedback() {
        var input = input();
        var findings = findings(input);
        var duplicate = new ArrayList<>(findings);
        duplicate.add(findings.getFirst());
        assertEquals(items(input, findings), items(input, duplicate.reversed()));
        var receipt = publisher.publish(REQUEST, input, items(input, findings), guards::incrementAndGet);

        assertEquals(new FindingPublication.Receipt(FindingPublication.Status.PUBLISHED, 85L), receipt);
        assertEquals(HEAD, payload.path("commit_id").asString());
        assertEquals("COMMENT", payload.path("event").asString());
        assertEquals(json.valueToTree(List.of(1001)), tokenRequest.path("repository_ids"));
        assertEquals(json.valueToTree(Map.of("metadata", "read", "pull_requests", "write")), tokenRequest.path("permissions"));
        var comments = payload.path("comments");
        assertTrue(comments.isArray());
        assertEquals(2, comments.size());
        var anchors = new java.util.HashMap<String, Integer>();
        for (var comment : comments) {
            assertFalse(comment.has("position"));
            assertEquals(PATH, comment.path("path").asString());
            anchors.put(comment.path("side").asString(), comment.path("line").intValue());
        }
        assertEquals(Map.of("LEFT", 8, "RIGHT", 10), anchors);
        String body = payload.path("body").asString();
        assertTrue(body.contains("reply in the PR conversation"));
        assertTrue(body.contains("<!-- review-request: " + REQUEST + " -->"));
        assertTrue(body.contains("no verified changed-line anchor"));
        for (var item : items(input, findings)) assertTrue(payload.toString().contains(item.id()));
        assertFalse(body.contains("@codex"));
        assertFalse(body.contains("<script>"));
        assertEquals(1, posts.get());
        assertEquals(1, revokes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"@@ -7,2 +9,2 @@\n shared\n-old behavior", "@@ -7 +9 @@\n-old behavior\n+new behavior",
            "@@ -7,2 +9,2 @@\n shared\n-old behavior\n+different content"})
    void usesGeneralFeedbackForUnverifiedAnchors(String patch) {
        this.patch = patch;
        var input = input();
        publisher.publish(REQUEST, input, items(input, List.of(findings(input).get(1))), guards::incrementAndGet);
        assertEquals(0, payload.path("comments").size());
        assertTrue(payload.path("body").asString().contains("Fix the new behavior"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blocksHeadOrBaseChangeDuringPreparation(boolean base) {
        staleAt = 2;
        changeBase = base;
        var input = input();
        var failure = assertThrows(ReviewRequestFailure.class,
                () -> publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet));
        assertEquals(ReviewRequestFailure.Code.STALE_HEAD, failure.code());
        assertEquals(0, guards.get());
        assertEquals(0, posts.get());
        assertEquals(1, revokes.get());
    }

    @Test
    void retainsUnconfirmedReceiptWhenGitHubAcceptsTheOlderCommitDuringAHeadChange() {
        advanceHeadDuringCreate = true;
        var input = input();
        var receipt = publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet);
        assertEquals(new FindingPublication.Receipt(FindingPublication.Status.HEAD_UNCONFIRMED, 85L), receipt);
        assertEquals(NEXT, headAtCreation);
        assertEquals(HEAD, payload.path("commit_id").asString());
        assertEquals(3, reads.get());
        assertEquals(1, posts.get());
    }

    @Test
    void reportsBaseOnlyMovementAfterCreateSeparately() {
        changeBaseDuringCreate = true;
        var input = input();
        var receipt = publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet);
        assertEquals(new FindingPublication.Receipt(FindingPublication.Status.BASE_UNCONFIRMED, 85L), receipt);
        assertEquals(1, posts.get());
    }

    @Test
    void reportsADefinitiveRejectionWithoutRetrying() {
        rejectReview = true;
        var input = input();
        var failure = assertThrows(ReviewRequestFailure.class,
                () -> publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet));
        assertEquals(ReviewRequestFailure.Code.REMOTE_REJECTED, failure.code());
        assertEquals(1, guards.get());
        assertEquals(1, posts.get());
        assertEquals(1, revokes.get());
    }

    @Test
    void unreadableFilesPageFallsBackToGeneralFeedback() {
        filesStatus = 500;
        var input = input();
        var receipt = publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet);
        assertEquals(FindingPublication.Status.PUBLISHED, receipt.status());
        assertEquals(0, payload.path("comments").size());
        assertTrue(payload.path("body").asString().contains("no verified changed-line anchor"));
        assertEquals(1, posts.get());
    }

    @Test
    void doesNotRetryTransportAfterALostReceipt() {
        lostReceipt = true;
        var input = input();
        assertThrows(ReviewRequestFailure.class,
                () -> publisher.publish(REQUEST, input, items(input, findings(input)), guards::incrementAndGet));
        assertEquals(1, guards.get());
        assertEquals(1, posts.get());
        assertEquals(1, revokes.get());
    }

    @Test
    void rejectsUncorroboratedProviderCoordinatesAndEvidence() {
        var input = input();
        var beyond = new DeepReview.Location(PATH, DeepReview.Side.RIGHT, 11);
        var finding = new DeepReview.Finding(Severity.HIGH, beyond, "Add a guard", "new behavior");
        assertThrows(IllegalArgumentException.class, () -> items(input, List.of(finding)));
        assertThrows(IllegalArgumentException.class, () -> items(input,
                List.of(new DeepReview.Finding(Severity.HIGH, null, "Add a guard", "invented"))));
        assertEquals(0, posts.get());
    }

    private DeepReview.Input input() {
        return new DeepReview.Input(new PullRequestId(SCOPE, 7), BASE, HEAD, 2, 1, 3, List.of(
                new DeepReview.DiffLine(new DeepReview.Location(PATH, DeepReview.Side.LEFT, 8),
                        DeepReview.Change.REMOVED, "old behavior"),
                new DeepReview.DiffLine(new DeepReview.Location(PATH, DeepReview.Side.RIGHT, 10),
                        DeepReview.Change.ADDED, "new behavior"),
                new DeepReview.DiffLine(new DeepReview.Location(PATH, DeepReview.Side.RIGHT, 9),
                        DeepReview.Change.CONTEXT, "shared")), "");
    }

    private List<DeepReview.Finding> findings(DeepReview.Input input) {
        return List.of(
                new DeepReview.Finding(Severity.HIGH, input.diff().get(0).location(), "Restore prior behavior", "old behavior"),
                new DeepReview.Finding(Severity.HIGH, input.diff().get(1).location(), "Fix the new behavior", "new behavior"),
                new DeepReview.Finding(Severity.LOW, input.diff().get(2).location(), "Check the shared behavior", "shared"),
                new DeepReview.Finding(Severity.LOW, null, "Avoid using @codex and <script>", "new behavior"));
    }

    private List<FindingPublication.Item> items(DeepReview.Input input, List<DeepReview.Finding> findings) {
        var result = new DeepReview.Result(UUID.randomUUID(), input.pr(), BASE, HEAD, 2, 1,
                "openai", "fixture", "resp_fixture", DeepReview.Status.COMPLETED, findings);
        return FindingPublication.validate(input, result);
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
