package io.github.stevdrey.prrevieworchestrator.adapters.github;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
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
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        blobSha = HexFormat.of().formatHex(digest.digest(bytes));
        var key = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded();
        Path pem = Files.writeString(directory.resolve("fixture.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
        var clock = Clock.systemUTC();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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
        server.createContext(GIT + "blobs/" + blobSha, exchange -> {
            reads.add(exchange.getRequestURI().toString());
            var payload = bytes.clone();
            if ("wrong contents".equals(mode)) payload[0] = 'x';
            respond(exchange, 200, Map.of("sha", blobSha, "encoding", "base64", "size", bytes.length,
                    "content", Base64.getEncoder().encodeToString(payload)));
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

    private void respond(HttpExchange exchange, int status, Object value) throws IOException {
        try (exchange) {
            byte[] data = json.writeValueAsBytes(value);
            exchange.sendResponseHeaders(status, data.length);
            exchange.getResponseBody().write(data);
        }
    }
}
