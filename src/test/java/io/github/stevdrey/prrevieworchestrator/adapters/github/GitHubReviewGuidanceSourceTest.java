package io.github.stevdrey.prrevieworchestrator.adapters.github;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.application.ReviewPromptRedaction;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GitHubReviewGuidanceSourceTest {
    private static final RepositoryScope SCOPE = new RepositoryScope(101, 1001);
    private static final String BASE = "b".repeat(40);
    private static final String TREE = "c".repeat(40);
    private static final String GIT = "/repos/example/project/git/";
    private static final String TEXT = "Base-commit guidance.\n";
    private static final String SKILLS_TREE = "e".repeat(40);
    private static final String SKILL_PATH = ".agents/skills/code-review/SKILL.md";

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<String> reads = new CopyOnWriteArrayList<>();
    private final AtomicInteger revokes = new AtomicInteger();
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private volatile JsonNode tokenRequest;
    private volatile String mode = "";
    private HttpServer server;
    private GitHubReviewGuidanceSource source;
    private String blobSha;

    @BeforeEach
    void setup(@TempDir Path directory) throws Exception {
        var bytes = TEXT.getBytes(StandardCharsets.UTF_8);
        var key = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded();
        Path pem = Files.writeString(directory.resolve("fixture.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
        var clock = Clock.systemUTC();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        blobSha = registerBlob(bytes);
        server.createContext("/app/installations/101/access_tokens", exchange -> {
            tokenRequest = json.readTree(exchange.getRequestBody());
            if ("token unavailable".equals(mode)) {
                respond(exchange, 503, Map.of("message", "synthetic upstream diagnostic"));
                return;
            }
            respond(exchange, 201, Map.of("token", "fixture-token",
                    "expires_at", clock.instant().plusSeconds(3600).toString(),
                    "permissions", Map.of("metadata", "read", "contents", "read"),
                    "repositories", List.of(Map.of("id", 1001, "full_name", "example/project"))));
        });
        server.createContext("/installation/token", exchange -> {
            try (exchange) {
                if ("DELETE".equals(exchange.getRequestMethod())) revokes.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext(GIT + "commits/" + BASE, exchange -> {
            reads.add(exchange.getRequestURI().toString());
            respond(exchange, 200, Map.of("sha", "wrong commit".equals(mode) ? TREE : BASE, "tree", Map.of("sha", TREE)));
        });
        server.createContext(GIT + "trees/" + TREE, exchange -> {
            reads.add(exchange.getRequestURI().toString());
            boolean recursive = "recursive=1".equals(exchange.getRequestURI().getQuery());
            if (!recursive) {
                // The scoped fallback lists only the root's direct entries.
                respond(exchange, 200, Map.of("sha", TREE, "truncated", "truncated".equals(mode),
                        "tree", List.of(
                                Map.of("path", "AGENTS.md", "mode", "100644", "type", "blob", "sha", blobSha, "size", bytes.length),
                                Map.of("path", "legacy.txt", "mode", "100664", "type", "blob", "sha", blobSha, "size", 1))));
                return;
            }
            respond(exchange, 200, Map.of("sha", TREE, "truncated", "truncated".equals(mode) || "fallback".equals(mode),
                    "tree", List.of(
                            Map.of("path", "AGENTS.md", "mode", "100644", "type", "blob", "sha", blobSha, "size", bytes.length),
                            Map.of("path", "legacy/old.txt", "mode", "100664", "type", "blob", "sha", blobSha, "size", 1),
                            Map.of("path", "src/AGENTS.md", "mode", "120000", "type", "blob", "sha", blobSha, "size", bytes.length),
                            Map.of("path", "vendor", "mode", "160000", "type", "commit", "sha", BASE))));
        });
        server.start();
        var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var authorization = new RepositoryAuthorization(Set.of(SCOPE), scope -> authorized.get());
        source = new GitHubReviewGuidanceSource(
                new GitHubInstallationTokens(authorization, new GitHubAppJwt("Iv1.fixture", pem, clock), clock, api), api);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void readsOnlyRegularBlobsFromExactBaseWithScopedReadToken() {
        try (var snapshot = source.open(SCOPE, BASE, List.of("AGENTS.md"))) {
            assertEquals(Set.of("AGENTS.md"), snapshot.files().keySet());
            assertEquals(TEXT, snapshot.read(snapshot.files().get("AGENTS.md")));
        }
        assertEquals(List.of(GIT + "commits/" + BASE, GIT + "trees/" + TREE + "?recursive=1",
                GIT + "blobs/" + blobSha), reads);
        assertEquals(json.valueToTree(List.of(1001)), tokenRequest.path("repository_ids"));
        assertEquals(json.valueToTree(Map.of("metadata", "read", "contents", "read")), tokenRequest.path("permissions"));
        assertEquals(1, revokes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong commit", "truncated", "wrong contents"})
    void rejectsIncompleteOrMismatchedEvidenceAndRevokesTheToken(String failure) {
        mode = failure;
        assertEquals(ReviewRequestFailure.Code.REMOTE_UNAVAILABLE, assertThrows(ReviewRequestFailure.class, () -> {
            try (var snapshot = source.open(SCOPE, BASE, List.of("AGENTS.md"))) {
                snapshot.read(snapshot.files().get("AGENTS.md"));
            }
        }).code());
        assertEquals(1, revokes.get());
    }

    @Test
    void truncatedRecursiveTreeFallsBackToScopedDirectoryReads() {
        mode = "fallback";
        try (var snapshot = source.open(SCOPE, BASE, List.of("src/deep/Example.java"))) {
            assertEquals(Set.of("AGENTS.md"), snapshot.files().keySet());
            assertEquals(TEXT, snapshot.read(snapshot.files().get("AGENTS.md")));
        }
        assertEquals(List.of(GIT + "commits/" + BASE, GIT + "trees/" + TREE + "?recursive=1", GIT + "trees/" + TREE,
                GIT + "blobs/" + blobSha), reads);
        assertEquals(1, revokes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"truncated", "oversized"})
    void overlappingSkillReadsPreserveTheGuidanceAndProvenanceOfTheCompleteTree(String fallback) throws Exception {
        configureOverlappingSkillTree();
        mode = "complete";
        var guidance = new RepositoryReviewGuidance(source, new ReviewPromptRedaction(null));
        var changed = new DeepReview.DiffLine(new DeepReview.Location(SKILL_PATH, DeepReview.Side.RIGHT, 1),
                DeepReview.Change.ADDED, "Update the skill.");
        var input = new DeepReview.Input(new PullRequestId(SCOPE, 3), BASE, TREE, 0, 0, 4, List.of(changed), "");
        var complete = guidance.load(input);
        mode = fallback;
        var scoped = guidance.load(input);

        assertEquals(List.of("AGENTS.md", ".agents/skills/code-review/AGENTS.md", SKILL_PATH),
                complete.excerpts().stream().map(ReviewGuidance.Excerpt::path).toList());
        assertEquals(complete, scoped);
        assertEquals(complete.provenance(), scoped.provenance());
        assertTrue(reads.contains(GIT + "trees/" + SKILLS_TREE + "?recursive=1"));
        assertEquals(2, revokes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conflicting SHA", "conflicting size", "duplicate response path"})
    void overlappingSkillReadsRejectConflictsAndMalformedListings(String failure) throws Exception {
        configureOverlappingSkillTree();
        mode = failure;

        assertEquals(ReviewRequestFailure.Code.REMOTE_UNAVAILABLE, assertThrows(ReviewRequestFailure.class,
                () -> source.open(SCOPE, BASE, List.of(SKILL_PATH))).code());
        assertTrue(reads.contains(GIT + "trees/" + SKILLS_TREE + "?recursive=1"));
        assertEquals(1, revokes.get());
    }

    @Test
    void mapsTokenIssuanceFailureToSanitizedRemoteUnavailable() {
        mode = "token unavailable";

        var failure = assertThrows(ReviewRequestFailure.class, () -> source.open(SCOPE, BASE, List.of("AGENTS.md")));

        assertEquals(ReviewRequestFailure.Code.REMOTE_UNAVAILABLE, failure.code());
        assertEquals("REMOTE_UNAVAILABLE", failure.getMessage());
        assertNull(failure.getCause());
        assertNotNull(tokenRequest);
        assertTrue(reads.isEmpty());
        assertEquals(0, revokes.get());
    }

    @Test
    void keepsAuthorizationDenialSeparateFromCredentialFailures() {
        authorized.set(false);

        assertThrows(AuthorizationDenied.class, () -> source.open(SCOPE, BASE, List.of("AGENTS.md")));
        assertNull(tokenRequest);
        assertTrue(reads.isEmpty());
    }

    @Test
    void rechecksRepositoryMembershipBeforeReadingABlob() {
        try (var snapshot = source.open(SCOPE, BASE, List.of("AGENTS.md"))) {
            authorized.set(false);
            assertThrows(AuthorizationDenied.class, () -> snapshot.read(snapshot.files().get("AGENTS.md")));
        }
        assertEquals(2, reads.size());
        assertEquals(1, revokes.get());
    }

    private void configureOverlappingSkillTree() throws NoSuchAlgorithmException {
        String agentsTree = "d".repeat(40);
        String skillTree = "f".repeat(40);
        String githubTree = "1".repeat(40);
        int size = TEXT.getBytes(StandardCharsets.UTF_8).length;
        var manifest = "[{\"prefix\":\".agents/skills\",\"skill\":\"code-review\"}]".getBytes(StandardCharsets.UTF_8);
        String manifestSha = registerBlob(manifest);

        server.removeContext(GIT + "trees/" + TREE);
        server.createContext(GIT + "trees/" + TREE, exchange -> {
            boolean recursive = "recursive=1".equals(exchange.getRequestURI().getQuery());
            if (recursive && "oversized".equals(mode)) {
                reads.add(exchange.getRequestURI().toString());
                try (exchange) {
                    byte[] oversized = new byte[2 * 1024 * 1024 + 1];
                    exchange.sendResponseHeaders(200, oversized.length);
                    exchange.getResponseBody().write(oversized);
                }
                return;
            }
            if (recursive) {
                respondTree(exchange, TREE, !"complete".equals(mode), List.of(blobEntry("AGENTS.md", blobSha, size),
                        blobEntry(".agents/skills/code-review/AGENTS.md", blobSha, size),
                        blobEntry(SKILL_PATH, blobSha, size),
                        blobEntry(".github/review-skills.json", manifestSha, manifest.length)));
                return;
            }
            respondTree(exchange, TREE, false, List.of(blobEntry("AGENTS.md", blobSha, size),
                    treeEntry(".agents", agentsTree), treeEntry(".github", githubTree)));
        });
        server.createContext(GIT + "trees/" + agentsTree,
                exchange -> respondTree(exchange, agentsTree, false, List.of(treeEntry("skills", SKILLS_TREE))));
        server.createContext(GIT + "trees/" + githubTree, exchange -> respondTree(exchange, githubTree, false,
                List.of(blobEntry("review-skills.json", manifestSha, manifest.length))));
        server.createContext(GIT + "trees/" + skillTree, exchange -> respondTree(exchange, skillTree, false,
                List.of(blobEntry("AGENTS.md", blobSha, size), blobEntry("SKILL.md", blobSha, size))));
        server.createContext(GIT + "trees/" + SKILLS_TREE, exchange -> {
            if (exchange.getRequestURI().getQuery() == null) {
                respondTree(exchange, SKILLS_TREE, false, List.of(treeEntry("code-review", skillTree)));
                return;
            }
            var skill = blobEntry("code-review/SKILL.md", "conflicting SHA".equals(mode) ? BASE : blobSha,
                    "conflicting size".equals(mode) ? size + 1 : size);
            respondTree(exchange, SKILLS_TREE, false, "duplicate response path".equals(mode) ? List.of(skill, skill)
                    : List.of(skill, blobEntry("code-review/AGENTS.md", blobSha, size)));
        });
    }

    private String registerBlob(byte[] bytes) throws NoSuchAlgorithmException {
        var hash = MessageDigest.getInstance("SHA-1");
        hash.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        String sha = HexFormat.of().formatHex(hash.digest(bytes));
        server.createContext(GIT + "blobs/" + sha, exchange -> {
            reads.add(exchange.getRequestURI().toString());
            var payload = bytes.clone();
            if ("wrong contents".equals(mode)) payload[0] = 'x';
            respond(exchange, 200, Map.of("sha", sha, "encoding", "base64", "size", bytes.length,
                    "content", Base64.getEncoder().encodeToString(payload)));
        });
        return sha;
    }

    private Map<String, Object> blobEntry(String path, String sha, int size) {
        return Map.of("path", path, "mode", "100644", "type", "blob", "sha", sha, "size", size);
    }

    private Map<String, Object> treeEntry(String path, String sha) {
        return Map.of("path", path, "mode", "040000", "type", "tree", "sha", sha);
    }

    private void respondTree(HttpExchange exchange, String sha, boolean truncated, List<Map<String, Object>> entries)
            throws IOException {
        reads.add(exchange.getRequestURI().toString());
        respond(exchange, 200, Map.of("sha", sha, "truncated", truncated, "tree", entries));
    }

    private void respond(HttpExchange exchange, int status, Object value) throws IOException {
        try (exchange) {
            byte[] data = json.writeValueAsBytes(value);
            exchange.sendResponseHeaders(status, data.length);
            exchange.getResponseBody().write(data);
        }
    }
}
