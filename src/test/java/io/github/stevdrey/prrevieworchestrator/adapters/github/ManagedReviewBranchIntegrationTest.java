package io.github.stevdrey.prrevieworchestrator.adapters.github;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcManagedBranchGate;
import io.github.stevdrey.prrevieworchestrator.application.AdvanceManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch.Advance;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.Severity;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchAuthority;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ManagedReviewBranchIntegrationTest {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            Objects.requireNonNull(System.getProperty("test.postgres.image"))).asCompatibleSubstituteFor("postgres"));
    private static final String HEAD = "a".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final String NEXT = "c".repeat(40);
    private static final RepositoryScope PUBLISHER = new RepositoryScope(101, 1001);
    private static final RepositoryScope WRITER = new RepositoryScope(102, 1001);
    private static final ManagedReviewBranch BRANCH = new ManagedReviewBranch(1001, "review/fixture");
    private static final String REPO = "/repos/example/project";
    private static final String PR = REPO + "/pulls/7";
    private static final String GET_REF = REPO + "/git/ref/heads/" + "review/fixture";
    private static final String UPDATE_REF = REPO + "/git/refs/heads/" + "review/fixture";
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicInteger posts = new AtomicInteger();
    private final AtomicInteger patches = new AtomicInteger();
    private volatile String remoteHead = HEAD;
    private volatile boolean foreignHead;
    private volatile boolean loseReviewReceipt;
    private volatile boolean loseAdvanceReceipt;
    private volatile boolean dropAdvanceBeforeApplying;
    private volatile boolean protectionActive = true;
    private volatile boolean rejectAdvance;
    private volatile String comparison = "ahead";
    private final CountDownLatch reviewArrived = new CountDownLatch(1);
    private volatile CountDownLatch releaseReview = new CountDownLatch(0);
    private HttpServer server;
    private URI api;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private GitHubFindingReviews publisher;
    private RepositoryAuthorization authorization;
    private GitHubManagedBranchWriter writer;
    private ManagedBranchAuthority authority;

    @BeforeEach
    void setup(@TempDir Path folder) throws Exception {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        jdbc.execute("TRUNCATE managed_review_branch_operations");
        manager = new DataSourceTransactionManager(source);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/installations/101/access_tokens", e -> issue(e, "publish", "pull_requests"));
        server.createContext("/app/installations/102/access_tokens", e -> issue(e, "writer", "contents"));
        server.createContext("/installation/token", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext(PR, e -> respond(e, 200, Map.of(
                "number", 7, "draft", false, "locked", false, "state", "open",
                "base", Map.of("repo", Map.of("id", 1001), "sha", BASE),
                "head", Map.of("repo", Map.of("id", foreignHead ? 1002 : 1001), "sha", remoteHead, "ref", BRANCH.name()))));
        server.createContext(PR + "/reviews", exchange -> {
            var body = json.readTree(exchange.getRequestBody());
            posts.incrementAndGet();
            reviewArrived.countDown();
            try {
                if (!releaseReview.await(3, TimeUnit.SECONDS) || loseReviewReceipt) {
                    exchange.close();
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.close();
                return;
            }
            int status = remoteHead.equals(body.path("commit_id").asString()) ? 200 : 422;
            respond(exchange, status, Map.of("id", 85, "state", "COMMENTED", "commit_id", remoteHead,
                    "body", body.path("body").asString(), "user", Map.of("type", "Bot", "login", "publisher[bot]")));
        });
        server.createContext(GET_REF, e -> respond(e, 200, reference()));
        server.createContext(REPO + "/compare/" + HEAD + "..." + NEXT, e -> respond(e, 200,
                Map.of("status", comparison, "behind_by", "ahead".equals(comparison) ? 0 : 1)));
        server.createContext(UPDATE_REF, exchange -> {
            if (!"Bearer writer".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                respond(exchange, 403, Map.of());
                return;
            }
            var body = json.readTree(exchange.getRequestBody());
            if (!"PATCH".equals(exchange.getRequestMethod()) || !body.path("force").isBoolean()
                    || body.path("force").asBoolean() || !NEXT.equals(body.path("sha").asString())) {
                respond(exchange, 422, Map.of());
                return;
            }
            patches.incrementAndGet();
            if (rejectAdvance) {
                respond(exchange, 422, Map.of("message", "Update is not a fast forward"));
                return;
            }
            if (dropAdvanceBeforeApplying) {
                exchange.close();
                return;
            }
            remoteHead = NEXT;
            if (loseAdvanceReceipt) exchange.close();
            else respond(exchange, 200, reference());
        });
        server.start();
        api = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var clock = Clock.systemUTC();
        byte[] key = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded();
        Path pem = Files.writeString(folder.resolve("fixture.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
        authorization = new RepositoryAuthorization(Set.of(PUBLISHER, WRITER), scope -> true);
        var tokens = new GitHubInstallationTokens(authorization, new GitHubAppJwt("42", pem, clock), clock, api);
        publisher = new GitHubFindingReviews(tokens, clock, "publisher[bot]", api, BRANCH);
        writer = new GitHubManagedBranchWriter(BRANCH, WRITER, tokens, clock, api);
        authority = new ManagedBranchAuthority() {
            @Override public void requireExclusiveWriter(ManagedReviewBranch branch, long writerAppId) {
                if (!protectionActive || !BRANCH.equals(branch) || writerAppId != 42) {
                    throw new ReviewRequestFailure(POLICY_DENIED);
                }
            }
            @Override public void requireAdvanceApproved(ManagedReviewBranch branch, Advance command) {
                if (command.actorId() != 17) throw new ReviewRequestFailure(ACTOR_DENIED);
            }
        };
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void reviewerAndWriterSerializeAcrossIndependentPostgresConnections() throws Exception {
        var command = command();
        releaseReview = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var review = workers.submit(this::publish);
            try {
                assertTrue(reviewArrived.await(3, TimeUnit.SECONDS));
                assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
                assertEquals(0, patches.get());
                assertEquals(HEAD, remoteHead);
            } finally {
                releaseReview.countDown();
            }
            assertEquals(FindingPublication.Status.PUBLISHED, review.get(4, TimeUnit.SECONDS).status());
        }
        assertTrue(advance().advance(command));
        assertFalse(advance().advance(command));
        assertEquals(1, posts.get());
        assertEquals(1, patches.get());
        assertEquals(NEXT, remoteHead);
        assertDenied(STALE_HEAD, this::publish);
        assertEquals(1, posts.get());
    }

    @Test
    void lostReviewResponseSurvivesStoreRecreationAndExcludesTheWriter() {
        loseReviewReceipt = true;
        assertDenied(OUTCOME_UNKNOWN, this::publish);
        assertHeld("PUBLISH");
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command()));
        assertEquals(HEAD, remoteHead);
        assertEquals(1, posts.get());
        assertEquals(0, patches.get());
    }

    @Test
    void lostAdvanceResponseBlocksBothDirectionsAcrossStoreRecreation() {
        loseAdvanceReceipt = true;
        var command = command();
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
        assertHeld("ADVANCE");
        assertDenied(OUTCOME_UNKNOWN, this::publish);
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
        assertEquals(NEXT, remoteHead);
        assertEquals(0, posts.get());
        assertEquals(1, patches.get());
    }

    @Test
    void recoveryObservesAnAppliedAdvanceWithoutRepeatingThePatch() {
        loseAdvanceReceipt = true;
        var command = command();
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
        assertTrue(advance().confirm(command));
        assertFalse(advance().confirm(command));
        assertFalse(advance().advance(command));
        assertDenied(STALE_HEAD, this::publish);
        assertEquals(1, patches.get());
    }

    @Test
    void unchangedRefCannotClearAnAmbiguousAdvance() throws IOException {
        dropAdvanceBeforeApplying = true;
        var command = command();
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
        assertDenied(OUTCOME_UNKNOWN, () -> advance().confirm(command));
        assertHeld("ADVANCE");
        var fence = jdbc.queryForObject("SELECT fence FROM managed_review_branch_operations", UUID.class);
        assertEquals(0L, recoverRejectedAdvance(command.id(), fence));
        assertDenied(OUTCOME_UNKNOWN, this::publish);
        assertEquals(1, patches.get());
        assertEquals(HEAD, remoteHead);
    }

    @Test
    void definitivelyRejectedAdvanceReleasesThePermit() {
        rejectAdvance = true;
        assertDenied(REMOTE_REJECTED, () -> advance().advance(command()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM managed_review_branch_operations", Integer.class));
        assertEquals(HEAD, remoteHead);
        rejectAdvance = false;
        assertTrue(advance().advance(command()));
        assertEquals(NEXT, remoteHead);
        assertEquals(2, patches.get());
    }

    @Test
    void rejectedAdvanceCanRecoverItsExactFenceWhenReleaseFails() throws IOException {
        rejectAdvance = true;
        var command = command();
        jdbc.execute("""
                CREATE FUNCTION fail_advance_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture cleanup failure'; END;
                $$
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_advance_delete BEFORE DELETE ON managed_review_branch_operations
                FOR EACH ROW EXECUTE FUNCTION fail_advance_delete()
                """);
        try {
            assertDenied(HUMAN_INTERVENTION_REQUIRED, () -> advance().advance(command));
        } finally {
            jdbc.execute("DROP TRIGGER fail_advance_delete ON managed_review_branch_operations");
            jdbc.execute("DROP FUNCTION fail_advance_delete()");
        }
        assertHeld("ADVANCE");
        var fence = jdbc.queryForObject("SELECT fence FROM managed_review_branch_operations", UUID.class);
        assertTrue(jdbc.queryForObject(
                "SELECT advance_rejected_at IS NOT NULL FROM managed_review_branch_operations", Boolean.class));
        assertDenied(OUTCOME_UNKNOWN, () -> advance().advance(command));
        assertEquals(HEAD, remoteHead);
        assertEquals(1, patches.get());
        assertEquals(0L, recoverRejectedAdvance(command.id(), UUID.randomUUID()));
        assertEquals(1L, recoverRejectedAdvance(command.id(), fence));
        assertEquals(0L, recoverRejectedAdvance(command.id(), fence));
        assertEquals(1, patches.get());
    }

    @Test
    void divergedAdvanceIsDeniedBeforeTheUpdate() {
        comparison = "diverged";
        assertDenied(POLICY_DENIED, () -> advance().advance(command()));
        assertEquals(0, patches.get());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM managed_review_branch_operations", Integer.class));
    }

    @Test
    void failedPermitReleaseAfterAPublicationRequiresIntervention() {
        var pr = new PullRequestId(PUBLISHER, 7);
        var input = new DeepReview.Input(pr, BASE, HEAD, 2, 1, 17, List.of(
                new DeepReview.DiffLine(new DeepReview.Location("src/Test.java", DeepReview.Side.RIGHT, 1),
                        DeepReview.Change.ADDED, "incorrect value")), "");
        var id = UUID.randomUUID();
        var result = new DeepReview.Result(id, pr, BASE, HEAD, 2, 1, "openai", "fixture", "response",
                DeepReview.Status.COMPLETED, List.of(new DeepReview.Finding(Severity.HIGH, null, "Correct the value",
                        "incorrect value")));
        assertDenied(HUMAN_INTERVENTION_REQUIRED, () -> gate().publish(BRANCH, id, HEAD, send -> {
            var receipt = publisher.publish(id, input, FindingPublication.validate(input, result), send);
            jdbc.update("UPDATE managed_review_branch_operations SET fence = gen_random_uuid()"); // Release cannot match.
            return receipt;
        }, receipt -> receipt.status() == FindingPublication.Status.PUBLISHED));
        assertEquals(1, posts.get());
        assertHeld("PUBLISH");
    }

    @Test
    void rejectsForkHeadsAndMissingProtectionBeforeAnyMutation() {
        foreignHead = true;
        assertDenied(POLICY_DENIED, this::publish);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM managed_review_branch_operations", Integer.class));
        protectionActive = false;
        assertDenied(POLICY_DENIED, this::publish);
        assertDenied(POLICY_DENIED, () -> advance().advance(command()));
        assertEquals(0, posts.get());
        assertEquals(0, patches.get());
    }

    @Test
    void loopbackRuleRejectsAnUnprivilegedDirectUpdate() throws Exception {
        var request = HttpRequest.newBuilder(api.resolve(UPDATE_REF)).header("Authorization", "Bearer unauthorized")
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{}")).build();
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(403, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals(HEAD, remoteHead);
        assertEquals(0, patches.get());
    }

    private void assertDenied(ReviewRequestFailure.Code code, Runnable action) {
        assertEquals(code, assertThrows(ReviewRequestFailure.class, action::run).code());
    }

    private void assertHeld(String kind) {
        assertEquals(Map.of("kind", kind, "state", "IN_FLIGHT"), jdbc.queryForMap(
                "SELECT kind, state FROM managed_review_branch_operations"));
    }

    private long recoverRejectedAdvance(UUID operation, UUID fence) throws IOException {
        var sql = Files.readString(Path.of("docs/development/recover-rejected-advance.sql"));
        return new NamedParameterJdbcTemplate(jdbc).queryForObject(sql, Map.of(
                "repository_id", BRANCH.repositoryId(), "branch_name", BRANCH.name(),
                "operation_id", operation, "fence", fence), Long.class);
    }

    private FindingPublication.Receipt publish() {
        var pr = new PullRequestId(PUBLISHER, 7);
        var input = new DeepReview.Input(pr, BASE, HEAD, 2, 1, 17, List.of(
                new DeepReview.DiffLine(new DeepReview.Location("src/Test.java", DeepReview.Side.RIGHT, 1),
                        DeepReview.Change.ADDED, "incorrect value")), "");
        var id = UUID.randomUUID();
        var item = new DeepReview.Finding(Severity.HIGH, null, "Correct the value", "incorrect value");
        var result = new DeepReview.Result(id, pr, BASE, HEAD, 2, 1, "openai", "fixture", "response",
                DeepReview.Status.COMPLETED, List.of(item));
        return gate().publish(BRANCH, id, HEAD, send -> {
            authority.requireExclusiveWriter(BRANCH, 42);
            return publisher.publish(id, input, FindingPublication.validate(input, result), send);
        }, receipt -> receipt.status() == FindingPublication.Status.PUBLISHED);
    }

    private Advance command() {
        return new Advance(UUID.randomUUID(), 17, HEAD, NEXT);
    }

    private AdvanceManagedReviewBranch advance() {
        return new AdvanceManagedReviewBranch(BRANCH, 42, WRITER, authorization, authority, gate(), writer::advance, writer::confirmApplied);
    }

    private JdbcManagedBranchGate gate() {
        return new JdbcManagedBranchGate(jdbc, manager);
    }

    private Map<String, Object> reference() {
        return Map.of("ref", BRANCH.ref(), "object", Map.of("type", "commit", "sha", remoteHead));
    }

    private void issue(HttpExchange exchange, String token, String permission) throws IOException {
        var request = json.readTree(exchange.getRequestBody());
        String access = permission.equals("contents") && "read".equals(request.path("permissions").path(permission).asString())
                ? "read" : "write";
        var permissions = Map.of("metadata", "read", permission, access);
        if (!json.valueToTree(permissions).equals(request.path("permissions"))
                || !json.valueToTree(List.of(1001)).equals(request.path("repository_ids"))) {
            respond(exchange, 403, Map.of());
            return;
        }
        respond(exchange, 201, Map.of("token", token, "expires_at", Clock.systemUTC().instant().plusSeconds(3600).toString(),
                "repositories", List.of(Map.of("id", 1001, "full_name", "example/project")), "permissions", permissions));
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            byte[] bytes = json.writeValueAsBytes(body);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
