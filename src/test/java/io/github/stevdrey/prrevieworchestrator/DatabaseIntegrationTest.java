package io.github.stevdrey.prrevieworchestrator;

import static io.github.stevdrey.prrevieworchestrator.TestSchema.LATEST_MIGRATION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jayway.jsonpath.JsonPath;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcFixWorkerAttempts;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcInstallationAuthorization;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Admission;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Diagnosis;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Repair;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.application.ReviewLifecycle;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcReviewStateStore;
import io.github.stevdrey.prrevieworchestrator.domain.CiEvidence;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestReview;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewTransition;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewTransition.Ci;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DatabaseIntegrationTest {
    private static final String HEAD = "a".repeat(40);
    private static final String NEXT_HEAD = "b".repeat(40);

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(Objects.requireNonNull(
            System.getProperty("test.postgres.image"), "test.postgres.image is set by Gradle from compose.yaml"))
            // Testcontainers does not parse tag+digest references as the plain "postgres" repository.
            .asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    int port;

    @Autowired
    DataSource dataSource;

    @Autowired
    Flyway flyway;

    private Connection connection;
    private UUID cycleId;

    @BeforeEach
    void seedIsolatedTransaction() throws SQLException {
        connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        execute("INSERT INTO installations (installation_id, account_id) VALUES (101, 1), (202, 2)");
        execute("INSERT INTO installation_repositories (installation_id, repository_id) VALUES (101, 1001), (101, 2002), (202, 1001)");
        cycleId = UUID.randomUUID();
        execute("""
                INSERT INTO review_cycles (id, installation_id, repository_id, pr_number, head_sha, stage, review_provider)
                VALUES (?, 101, 1001, 7, ?, 'BASELINE', 'fixture-provider')
                """, cycleId, HEAD);
    }

    @AfterEach
    void rollbackFixtures() throws SQLException {
        if (connection != null) {
            try {
                connection.rollback();
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void authorizationRequiresAllowlistActiveInstallationAndEnabledRepository() throws SQLException {
        // Share this test's uncommitted connection; fixtures still roll back after every test.
        var authority = new JdbcInstallationAuthorization(new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
        var scope = new RepositoryScope(101, 1001);
        var authorization = new RepositoryAuthorization(
                Set.of(scope, new RepositoryScope(101, 3003), new RepositoryScope(202, 1001)), authority);
        assertThrows(SecurityException.class, () -> authorization.requireAuthorized(scope));
        execute("UPDATE installation_repositories SET enabled = true WHERE installation_id = 101 AND repository_id = 1001");
        authorization.requireAuthorized(scope);
        // Allowlisted crossed pair: the disabled (202, 1001) row must not borrow the enabled (101, 1001) row.
        assertThrows(SecurityException.class, () -> authorization.requireAuthorized(new RepositoryScope(202, 1001)));
        assertThrows(SecurityException.class, () -> authorization.requireAuthorized(new RepositoryScope(101, 3003)));
        for (String status : new String[] {"SUSPENDED", "REVOKED"}) {
            execute("UPDATE installations SET status = ? WHERE installation_id = 101", status);
            assertThrows(SecurityException.class, () -> authorization.requireAuthorized(scope));
        }
        execute("UPDATE installations SET status = 'ACTIVE' WHERE installation_id = 101");
        authorization.requireAuthorized(scope);
        execute("UPDATE installation_repositories SET enabled = false WHERE installation_id = 101 AND repository_id = 1001");
        assertThrows(SecurityException.class, () -> authorization.requireAuthorized(scope));
    }

    @Test
    void fixWorkerReservationsEnforceOperatorScopeGlobalSlotReplayAndCleanup() throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        var scope = new RepositoryScope(303, 3003);
        var operatorData = fixWorkerLogin("issue35_operator");
        var operator = new JdbcTemplate(operatorData);
        var store = new JdbcFixWorkerAttempts(operator, new DataSourceTransactionManager(operatorData));
        var peerData = fixWorkerLogin("issue35_peer");
        var peer = new JdbcFixWorkerAttempts(new JdbcTemplate(peerData), new DataSourceTransactionManager(peerData));
        var adminData = fixWorkerLogin("issue35_recovery");
        var admin = new JdbcTemplate(adminData);
        String digest = "c".repeat(64);
        String image = "sha256:" + digest;
        var first = new Approval(new PullRequestId(scope, 1), HEAD, 123, digest, image);
        var second = new Approval(new PullRequestId(scope, 2), HEAD, 123, digest, image);
        var third = new Approval(new PullRequestId(scope, 3), HEAD, 123, digest, image);
        var firstId = UUID.randomUUID();
        var secondId = UUID.randomUUID();
        var thirdId = UUID.randomUUID();

        jdbc.execute("CREATE ROLE issue35_operator LOGIN PASSWORD 'fix-worker-fixture-only'");
        jdbc.execute("CREATE ROLE issue35_peer LOGIN PASSWORD 'fix-worker-fixture-only'");
        jdbc.execute("CREATE ROLE issue35_recovery LOGIN PASSWORD 'fix-worker-fixture-only'");
        jdbc.execute("GRANT USAGE ON SCHEMA public TO issue35_operator, issue35_peer, issue35_recovery");
        jdbc.execute("""
                GRANT EXECUTE ON FUNCTION fix_worker_operator_allowed(bigint, bigint, bigint),
                    reserve_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text),
                    finish_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text)
                TO issue35_operator, issue35_peer
                """);
        jdbc.execute("GRANT EXECUTE ON FUNCTION recover_fix_worker_attempt(uuid) TO issue35_recovery");

        jdbc.update("INSERT INTO installations (installation_id, account_id) VALUES (303, 3)");
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (303, 3003, true), (303, 3004, true)
                """);
        jdbc.update("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha)
                VALUES (303, 3003, 1, ?), (303, 3003, 2, ?), (303, 3003, 3, ?), (303, 3004, 1, ?)
                """, HEAD, HEAD, HEAD, HEAD);
        try {
            for (String table : List.of("fix_worker_attempts", "fix_worker_operators", "installations",
                    "installation_repositories", "pr_review_states", "repository_review_policy_versions")) {
                assertJdbcState("42501", () -> operator.queryForList("SELECT * FROM " + table));
            }
            assertJdbcState("42501", () -> operator.update("UPDATE fix_worker_operators SET operator_id = operator_id"));
            assertJdbcState("42501", () -> operator.update("UPDATE fix_worker_attempts SET status = status"));
            assertJdbcState("42501", () -> operator.update("INSERT INTO fix_worker_attempts DEFAULT VALUES"));
            assertJdbcState("42501", () -> operator.queryForObject(
                    "SELECT fix_worker_target_current(303, 3003, 1, ?, 123)", Boolean.class, HEAD));
            assertJdbcState("42501", () -> new JdbcFixWorkerAttempts(admin, new DataSourceTransactionManager(adminData))
                    .reserve(firstId, first));

            assertFalse(store.operatorAllowed(scope, 123));
            assertFalse(store.reserve(firstId, first));
            jdbc.update("""
                    INSERT INTO fix_worker_operators VALUES (303, 3003, 'issue35_operator', 123),
                        (303, 3003, 'issue35_peer', 123)
                    """);
            assertTrue(store.operatorAllowed(scope, 123));
            assertFalse(store.operatorAllowed(scope, 456));
            var otherScope = new RepositoryScope(303, 3004);
            assertFalse(store.operatorAllowed(otherScope, 123));
            assertFalse(store.reserve(firstId, new Approval(new PullRequestId(otherScope, 1), HEAD, 123, digest, image)));
            assertFalse(store.reserve(firstId, new Approval(first.pr(), NEXT_HEAD, 123, digest, image)));
            assertFalse(store.reserve(firstId, new Approval(first.pr(), HEAD, 456, digest, image)));

            boolean wonFirst;
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var start = new CountDownLatch(1);
                var a = threads.submit(() -> {
                    start.await();
                    return store.reserve(firstId, first);
                });
                var b = threads.submit(() -> {
                    start.await();
                    return store.reserve(secondId, second);
                });
                start.countDown();
                wonFirst = a.get(10, TimeUnit.SECONDS);
                assertEquals(!wonFirst, b.get(10, TimeUnit.SECONDS));
            }

            var winner = wonFirst ? first : second;
            var winnerId = wonFirst ? firstId : secondId;
            var next = wonFirst ? second : first;
            var nextId = wonFirst ? secondId : firstId;
            assertThrows(IllegalStateException.class, () -> peer.finish(winnerId, winner, Status.NO_PATCH, null));
            assertJdbcState("23514", () -> operator.queryForObject("""
                    SELECT finish_fix_worker_attempt(?, 303, 3003, ?, ?, 123, 'RECOVERED', NULL)
                    """, String.class, winnerId, winner.pr().number(), HEAD));
            jdbc.update("""
                    UPDATE pr_review_states SET head_sha = ?
                    WHERE installation_id = 303 AND repository_id = 3003 AND pr_number = ?
                    """, NEXT_HEAD, winner.pr().number());
            assertEquals(Status.STALE, store.finish(winnerId, winner, Status.PROPOSED, digest));
            assertNull(jdbc.queryForObject("SELECT patch_sha256 FROM fix_worker_attempts WHERE attempt_id = ?",
                    String.class, winnerId));
            jdbc.update("""
                    UPDATE pr_review_states SET head_sha = ?
                    WHERE installation_id = 303 AND repository_id = 3003 AND pr_number = ?
                    """, HEAD, winner.pr().number());
            assertFalse(store.reserve(UUID.randomUUID(), winner));
            assertTrue(store.reserve(nextId, next));
            assertEquals(Status.CLEANUP_REQUIRED, store.finish(nextId, next, Status.CLEANUP_REQUIRED, null));
            assertJdbcState("42501", () -> operator.queryForObject(
                    "SELECT recover_fix_worker_attempt(?)", Boolean.class, nextId));
            assertFalse(store.reserve(thirdId, third));
            assertTrue(admin.queryForObject("SELECT recover_fix_worker_attempt(?)", Boolean.class, nextId));
            assertFalse(admin.queryForObject("SELECT recover_fix_worker_attempt(?)", Boolean.class, nextId));
            assertFalse(store.reserve(UUID.randomUUID(), next));
            jdbc.update(OWNER_SWITCH, 303, 3003, 3, HEAD, "STOP_REVIEWS");
            assertFalse(store.reserve(thirdId, third), "owner emergency stop");
            jdbc.update(OWNER_SWITCH, 303, 3003, 3, HEAD, "RESTORE_REVIEWS");
            assertTrue(store.reserve(thirdId, third));
            assertEquals(Status.PROPOSED, store.finish(thirdId, third, Status.PROPOSED, digest));
            assertEquals(digest, jdbc.queryForObject("SELECT patch_sha256 FROM fix_worker_attempts WHERE attempt_id = ?",
                    String.class, thirdId));
            assertEquals("issue35_operator", jdbc.queryForObject(
                    "SELECT operator_role FROM fix_worker_attempts WHERE attempt_id = ?", String.class, thirdId));
            var newer = new Approval(third.pr(), NEXT_HEAD, 123, digest, image);
            jdbc.update("UPDATE pr_review_states SET head_sha = ? WHERE installation_id = 303 AND pr_number = 3", NEXT_HEAD);
            var revokedId = UUID.randomUUID();
            assertTrue(store.reserve(revokedId, newer));
            jdbc.update("DELETE FROM fix_worker_operators WHERE database_role = 'issue35_operator'");
            assertEquals(Status.STALE, store.finish(revokedId, newer, Status.PROPOSED, digest));
            assertNull(jdbc.queryForObject("SELECT patch_sha256 FROM fix_worker_attempts WHERE attempt_id = ?",
                    String.class, revokedId));
        } finally {
            jdbc.update("DELETE FROM fix_worker_attempts WHERE installation_id = 303");
            jdbc.update("DELETE FROM fix_worker_operators WHERE installation_id = 303");
            jdbc.update("DELETE FROM owner_actions WHERE installation_id = 303");
            jdbc.update("DELETE FROM owner_grants WHERE installation_id = 303");
            jdbc.update("DELETE FROM pr_review_states WHERE installation_id = 303");
            jdbc.update("DELETE FROM installation_repositories WHERE installation_id = 303");
            jdbc.update("DELETE FROM installations WHERE installation_id = 303");
            for (String role : List.of("issue35_operator", "issue35_peer", "issue35_recovery")) {
                jdbc.execute("DROP OWNED BY " + role);
                jdbc.execute("DROP ROLE " + role);
            }
        }
    }

    @Test
    void ciRepairBindsTheWorkflowAndCurrentObservationAndPausesOnARepeatedFailure() throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        var scope = new RepositoryScope(360, 3601);
        var pr = new PullRequestId(scope, 7);
        var other = new PullRequestId(scope, 8);
        var operatorData = fixWorkerLogin("issue36_operator");
        var operator = new JdbcTemplate(operatorData);
        var store = new JdbcFixWorkerAttempts(operator, new DataSourceTransactionManager(operatorData));
        var lifecycle = new ReviewLifecycle(new JdbcReviewStateStore(jdbc, new DataSourceTransactionManager(dataSource)),
                new RepositoryAuthorization(Set.of(scope), new JdbcInstallationAuthorization(jdbc)));

        try {
            openRepairFixture(jdbc, scope);
            var first = lifecycle.create(pr, HEAD);
            lifecycle.create(other, HEAD);
            UUID oldObservation = UUID.randomUUID();
            first = observeWorkflow(lifecycle, first, oldObservation, 55, Ci.FAILED);
            UUID observation = UUID.randomUUID();
            first = observeWorkflow(lifecycle, first, observation, 55, Ci.FAILED);
            var approved = ciRepair(pr, HEAD, observation, 55);
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), ciRepair(pr, HEAD, oldObservation, 55)));
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), ciRepair(pr, HEAD, observation, 56)));
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), ciRepair(other, HEAD, observation, 55)));
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), ciRepair(pr, NEXT_HEAD, observation, 55)));
            assertJdbcState("42501", () -> operator.update("UPDATE fix_worker_attempts SET status = 'PROPOSED'"));

            var admitted = UUID.randomUUID();
            assertEquals(Admission.RESERVED, store.reserve(admitted, approved));
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), approved));
            assertThrows(IllegalStateException.class,
                    () -> store.finish(admitted, approved.source(), Status.PROPOSED, "d".repeat(64)));
            first = observeWorkflow(lifecycle, first, UUID.randomUUID(), 55, Ci.FAILED);
            // The workflow still fails on the same head visit, so the newer observation keeps the proposal.
            assertEquals(Status.PROPOSED, store.finish(admitted, approved, Status.PROPOSED, "d".repeat(64)));
            assertEquals("d".repeat(64), jdbc.queryForObject("SELECT patch_sha256 FROM fix_worker_attempts WHERE attempt_id = ?",
                    String.class, admitted));

            // A green observation breaks comparison with the previous repair attempt.
            first = observeWorkflow(lifecycle, first, UUID.randomUUID(), 55, Ci.PASSED);
            var next = changeRepairHead(lifecycle, first, NEXT_HEAD);
            var nextObservation = UUID.randomUUID();
            next = observeWorkflow(lifecycle, next, nextObservation, 55, Ci.FAILED);
            var nextRepair = ciRepair(pr, NEXT_HEAD, nextObservation, 55);
            var nextId = UUID.randomUUID();
            assertEquals(Admission.RESERVED, store.reserve(nextId, nextRepair));
            assertEquals(Status.PROPOSED, store.finish(nextId, nextRepair, Status.PROPOSED, "d".repeat(64)));

            // A candidate and a later pass for workflow 56 leave workflow 55's history intact.
            var third = changeRepairHead(lifecycle, next, "3".repeat(40));
            var thirdObservation = UUID.randomUUID();
            third = observeRepairWorkflows(lifecycle, third, thirdObservation, Ci.FAILED, Ci.FAILED);
            var otherRepair = ciRepair(pr, third.headSha(), thirdObservation, 56);
            var otherId = UUID.randomUUID();
            assertEquals(Admission.RESERVED, store.reserve(otherId, otherRepair));
            assertEquals(Status.TEST_FAILED, store.finish(otherId, otherRepair, Status.TEST_FAILED, null));
            third = observeRepairWorkflows(lifecycle, third, UUID.randomUUID(), Ci.FAILED, Ci.PASSED);
            String fourthHead = "4".repeat(40);
            var fourth = changeRepairHead(lifecycle, third, fourthHead);
            var fourthObservation = UUID.randomUUID();
            fourth = observeRepairWorkflows(lifecycle, fourth, fourthObservation, Ci.FAILED, Ci.FAILED);
            var repeated = ciRepair(pr, fourthHead, fourthObservation, 55);
            var pauseId = UUID.randomUUID();
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var attemptA = workers.submit(() -> store.reserve(pauseId, repeated));
                var attemptB = workers.submit(() -> store.reserve(UUID.randomUUID(), repeated));
                assertEquals(Set.of(Admission.CI_NO_PROGRESS, Admission.REJECTED),
                        Set.of(attemptA.get(5, TimeUnit.SECONDS), attemptB.get(5, TimeUnit.SECONDS)));
            }
            var paused = lifecycle.find(pr).orElseThrow();
            assertEquals(fourth.version() + 1, paused.version());
            assertEquals(PullRequestReview.Intervention.NO_PROGRESS, paused.intervention());
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM fix_worker_attempts a JOIN pr_review_transitions t
                        ON a.attempt_id = t.transition_id AND a.installation_id = t.installation_id
                    WHERE a.installation_id = 360 AND a.status = 'CI_NO_PROGRESS' AND t.action = 'STOP_NO_PROGRESS'
                    """, Integer.class));
            var resumed = lifecycle.apply(pr, new ReviewTransition(UUID.randomUUID(), paused.version(), fourthHead,
                    ReviewTransition.Action.RESUME, null, repairGates()));
            assertEquals(Admission.REJECTED, store.reserve(UUID.randomUUID(), repeated));
            assertEquals(resumed, lifecycle.find(pr).orElseThrow());
        } finally {
            closeRepairFixture(jdbc, scope);
        }
    }

    @Test
    void ciRepairComparesOnlyTriedRepairsAndChecksTheWorkflowAtRelease() throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        var scope = new RepositoryScope(361, 3611);
        var operatorData = fixWorkerLogin("issue36_operator");
        var store = new JdbcFixWorkerAttempts(new JdbcTemplate(operatorData), new DataSourceTransactionManager(operatorData));
        var lifecycle = new ReviewLifecycle(new JdbcReviewStateStore(jdbc, new DataSourceTransactionManager(dataSource)),
                new RepositoryAuthorization(Set.of(scope), new JdbcInstallationAuthorization(jdbc)));
        String c = "c".repeat(40), d = "d".repeat(40), e = "e".repeat(40);
        try {
            openRepairFixture(jdbc, scope);

            // An infrastructure failure tried no repair. A human resume starts a fresh comparison.
            var pr = new PullRequestId(scope, 7);
            var review = lifecycle.create(pr, HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.WORKER_FAILED);
            review = changeRepairHead(lifecycle, review, NEXT_HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.TEST_FAILED);
            review = changeRepairHead(lifecycle, review, c);
            review = attemptRepair(lifecycle, store, review, Admission.CI_NO_PROGRESS, null);
            review = lifecycle.apply(pr, new ReviewTransition(UUID.randomUUID(), review.version(), c,
                    ReviewTransition.Action.RESUME, null, repairGates()));
            review = changeRepairHead(lifecycle, review, d);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.TEST_FAILED);
            review = changeRepairHead(lifecycle, review, e);
            attemptRepair(lifecycle, store, review, Admission.CI_NO_PROGRESS, null);

            // The repaired workflow passed on the next head even though another required workflow failed.
            review = lifecycle.create(new PullRequestId(scope, 8), HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.TEST_FAILED);
            review = changeRepairHead(lifecycle, review, NEXT_HEAD);
            review = observeRepairWorkflows(lifecycle, review, UUID.randomUUID(), Ci.PASSED, Ci.FAILED);
            assertEquals(Ci.FAILED, review.ci());
            review = changeRepairHead(lifecycle, review, c);
            attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.TEST_FAILED);

            // A pass, or a new visit to the same SHA, makes a verified proposal stale.
            for (boolean confirmed : List.of(false, true)) {
                review = lifecycle.create(new PullRequestId(scope, confirmed ? 10 : 9), HEAD);
                var observation = UUID.randomUUID();
                review = observeWorkflow(lifecycle, review, observation, 55, Ci.FAILED);
                var repair = ciRepair(review.pr(), HEAD, observation, 55);
                var id = UUID.randomUUID();
                assertEquals(Admission.RESERVED, store.reserve(id, repair));
                if (confirmed) {
                    review = lifecycle.apply(review.pr(), new ReviewTransition(UUID.randomUUID(), review.version(), HEAD,
                            ReviewTransition.Action.CONFIRM_HEAD, null, repairGates()));
                }
                observeWorkflow(lifecycle, review, UUID.randomUUID(), 55, confirmed ? Ci.FAILED : Ci.PASSED);
                assertEquals(Status.STALE, store.finish(id, repair, Status.PROPOSED, "d".repeat(64)));
            }

            // A transient pass of the approved workflow ends that approval, even if it fails again.
            // Passing only the other workflow remains compatible with the same failed approval.
            for (boolean approvedWorkflowPassed : List.of(false, true)) {
                review = lifecycle.create(new PullRequestId(scope, approvedWorkflowPassed ? 12 : 11), HEAD);
                var observation = UUID.randomUUID();
                review = observeRepairWorkflows(lifecycle, review, observation, Ci.FAILED, Ci.FAILED);
                var repair = ciRepair(review.pr(), HEAD, observation, 55);
                var id = UUID.randomUUID();
                assertEquals(Admission.RESERVED, store.reserve(id, repair));
                review = approvedWorkflowPassed
                        ? observeRepairWorkflows(lifecycle, review, UUID.randomUUID(), Ci.PASSED, Ci.FAILED)
                        : observeRepairWorkflows(lifecycle, review, UUID.randomUUID(), Ci.FAILED, Ci.PASSED);
                assertEquals(Ci.FAILED, review.ci());
                observeRepairWorkflows(lifecycle, review, UUID.randomUUID(), Ci.FAILED, Ci.FAILED);
                String digest = "d".repeat(64);
                assertEquals(approvedWorkflowPassed ? Status.STALE : Status.PROPOSED,
                        store.finish(id, repair, Status.PROPOSED, digest));
                assertEquals(approvedWorkflowPassed ? null : digest, jdbc.queryForObject(
                        "SELECT patch_sha256 FROM fix_worker_attempts WHERE attempt_id = ?", String.class, id));
            }

            review = lifecycle.create(new PullRequestId(scope, 13), HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.NO_PATCH);
            review = attemptRepair(lifecycle, store, review, Admission.REJECTED, null);
            review = changeRepairHead(lifecycle, review, NEXT_HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.NO_PATCH);
            review = attemptRepair(lifecycle, store, review, Admission.REJECTED, null);
            assertNull(review.intervention());

            review = lifecycle.create(new PullRequestId(scope, 14), HEAD);
            review = attemptRepair(lifecycle, store, review, Admission.RESERVED, Status.TEST_FAILED);
            review = changeRepairHead(lifecycle, review, NEXT_HEAD);
            var newFailure = UUID.randomUUID();
            observeWorkflow(lifecycle, review, newFailure, 55, Ci.FAILED);
            var originalProfile = ciRepair(review.pr(), NEXT_HEAD, newFailure, 55);
            var changedProfile = new Repair(originalProfile.source(), newFailure, 55, originalProfile.diagnosis(),
                    "another-regression", originalProfile.verifierImage(), originalProfile.files());
            var changedId = UUID.randomUUID();
            assertEquals(Admission.RESERVED, store.reserve(changedId, changedProfile));
            assertEquals(Status.TEST_FAILED, store.finish(changedId, changedProfile, Status.TEST_FAILED, null));
        } finally {
            closeRepairFixture(jdbc, scope);
        }
    }

    @Test
    void ciRepairPauseDoesNotDeadlockWithAManualReservation() throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        var scope = new RepositoryScope(362, 3621);
        var pr = new PullRequestId(scope, 7);
        var operatorData = fixWorkerLogin("issue36_operator");
        var store = new JdbcFixWorkerAttempts(new JdbcTemplate(operatorData), new DataSourceTransactionManager(operatorData));
        var lifecycle = new ReviewLifecycle(new JdbcReviewStateStore(jdbc, new DataSourceTransactionManager(dataSource)),
                new RepositoryAuthorization(Set.of(scope), new JdbcInstallationAuthorization(jdbc)));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            openRepairFixture(jdbc, scope);
            jdbc.update("""
                    INSERT INTO fix_worker_operators (installation_id, repository_id, database_role, operator_id)
                    VALUES (362, 3621, current_user, 123)
                    """);
            var review = attemptRepair(lifecycle, store, lifecycle.create(pr, HEAD), Admission.RESERVED, Status.TEST_FAILED);
            review = changeRepairHead(lifecycle, review, NEXT_HEAD);
            var observation = UUID.randomUUID();
            observeWorkflow(lifecycle, review, observation, 55, Ci.FAILED);

            // The manual reservation already holds its state-row share lock when the CI repair decides to pause.
            var ciRepair = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(tx -> {
                jdbc.queryForList("SELECT 1 FROM pr_review_states WHERE installation_id = 362 FOR SHARE");
                var pausing = workers.submit(() -> store.reserve(UUID.randomUUID(), ciRepair(pr, NEXT_HEAD, observation, 55)));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted)", Boolean.class))) {
                    assertTrue(System.nanoTime() < deadline, "The CI repair did not wait for the state row");
                    Thread.onSpinWait();
                }
                assertEquals(Boolean.TRUE, jdbc.queryForObject(
                        "SELECT reserve_fix_worker_attempt(?, 362, 3621, 7, ?, 123, ?, ?)", Boolean.class,
                        UUID.randomUUID(), NEXT_HEAD, "c".repeat(64), "sha256:" + "a".repeat(64)));
                return pausing;
            });
            assertEquals(Admission.REJECTED, ciRepair.get(5, TimeUnit.SECONDS));
        } finally {
            closeRepairFixture(jdbc, scope);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FIX_WORKER_CI_HOST_CANARY", matches = "synthetic")
    void packagedCiRepairRunsTwoImagesAndSettlesItsSlot(@TempDir Path staging) throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        var scope = new RepositoryScope(363, 3631);
        var lifecycle = new ReviewLifecycle(new JdbcReviewStateStore(jdbc, new DataSourceTransactionManager(dataSource)),
                new RepositoryAuthorization(Set.of(scope), new JdbcInstallationAuthorization(jdbc)));
        var jar = Path.of(Objects.requireNonNull(System.getenv("FIX_WORKER_CI_JAR"))).toAbsolutePath();
        assertTrue(Files.isRegularFile(jar), "Build the packaged command first");
        String proposer = System.getenv("FIX_WORKER_CI_PROPOSER");
        String verifier = System.getenv("FIX_WORKER_CI_VERIFIER");
        assertTrue(proposer != null && proposer.matches("sha256:[0-9a-f]{64}"));
        assertTrue(verifier != null && verifier.matches("sha256:[0-9a-f]{64}") && !verifier.equals(proposer));

        try {
            openRepairFixture(jdbc, scope);
            var cases = List.of(
                    Map.entry("success", Status.PROPOSED),
                    Map.entry("success", Status.NOT_REPRODUCED),
                    Map.entry("empty", Status.NO_PATCH),
                    Map.entry("outside", Status.OUT_OF_SCOPE),
                    Map.entry("ineffective", Status.TEST_FAILED));
            int prNumber = 0;
            for (var scenario : cases) {
                var pr = new PullRequestId(scope, ++prNumber);
                var review = lifecycle.create(pr, HEAD);
                var observation = UUID.randomUUID();
                observeWorkflow(lifecycle, review, observation, 55, Ci.FAILED);

                Path directory = Files.createDirectory(staging.resolve("case-" + pr.number()));
                Files.writeString(directory.resolve("value.txt"), scenario.getValue() == Status.NOT_REPRODUCED
                        ? "new\n" : "old\n");
                Path archive = directory.resolve("source.tar");
                var tar = new ProcessBuilder("tar", "-C", directory.toString(), "--mode=0644", "-cf",
                        archive.toString(), "value.txt").redirectError(ProcessBuilder.Redirect.INHERIT).start();
                assertTrue(tar.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, tar.exitValue());
                String archiveHash = ProposeFix.sha256(Files.readAllBytes(archive));
                Path permit = Files.createFile(directory.resolve("permit"));
                Path output = directory.resolve("proposal.patch");
                Path transcript = directory.resolve("command.log");
                var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-jar", jar.toString(), "propose-ci-fix", HEAD, archiveHash, archive.toString(),
                        output.toString(), observation.toString(), "TEST_FAILURE").redirectErrorStream(true)
                        .redirectOutput(transcript.toFile());
                var environment = command.environment();
                environment.keySet().retainAll(Set.of("PATH", "HOME", "XDG_RUNTIME_DIR"));
                environment.put("DB_URL", POSTGRES.getJdbcUrl());
                environment.put("DB_USER", "issue36_operator");
                environment.put("DB_PASSWORD", "fix-worker-fixture-only");
                environment.put("GITHUB_TOKEN", "synthetic-github-canary");
                environment.put("OPENAI_API_KEY", "synthetic-provider-canary");
                environment.put("SPRING_APPLICATION_JSON", ciCanaryConfiguration(pr, permit, proposer, verifier,
                        scenario.getKey()));
                long started = System.nanoTime();
                var process = command.start();
                if (!process.waitFor(160, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new AssertionError("Packaged repair exceeded the fixture deadline");
                }
                String result = Files.readString(transcript).strip();
                assertEquals(scenario.getValue().name(), result);
                boolean proposed = scenario.getValue() == Status.PROPOSED;
                assertEquals(proposed || scenario.getValue() == Status.NO_PATCH ? 0 : 1, process.exitValue());
                assertEquals(proposed, Files.exists(output));
                if (proposed) {
                    assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(output));
                    assertTrue(Files.readString(output).endsWith("-old\n+new\n"));
                }
                var attempt = jdbc.queryForMap("""
                        SELECT attempt_id, status, archive_sha256, patch_sha256, image_id, repair_verifier_image_id
                        FROM fix_worker_attempts WHERE installation_id = ? AND repository_id = ? AND pr_number = ?
                        """, scope.installationId(), scope.repositoryId(), pr.number());
                assertEquals(result, attempt.get("status"));
                assertEquals(archiveHash, attempt.get("archive_sha256"));
                assertEquals(proposer, attempt.get("image_id"));
                assertEquals(verifier, attempt.get("repair_verifier_image_id"));
                assertEquals(proposed ? ProposeFix.sha256(Files.readAllBytes(output)) : null, attempt.get("patch_sha256"));
                var container = new ProcessBuilder("/usr/bin/podman", "--remote=false", "container", "exists",
                        "pr-fix-" + attempt.get("attempt_id")).start();
                assertTrue(container.waitFor(10, TimeUnit.SECONDS));
                assertEquals(1, container.exitValue(), "The repair container must have been removed");
                System.out.printf("CI repair fixture %s %s: %d ms, attempt %s%n", scenario.getKey(), result,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), attempt.get("attempt_id"));
            }
        } finally {
            closeRepairFixture(jdbc, scope);
        }
    }

    private String ciCanaryConfiguration(PullRequestId pr, Path permit, String proposer, String verifier, String profile) {
        return JsonMapper.shared().writeValueAsString(Map.of("orchestrator", Map.of(
                "github", Map.of("repositories", Map.of(Long.toString(pr.scope().installationId()),
                        List.of(pr.scope().repositoryId()))),
                "fix-worker", Map.of("enabled", true, "permit-file", permit.toString(),
                        "installation-id", pr.scope().installationId(), "repository-id", pr.scope().repositoryId(),
                        "pr-number", pr.number(), "operator-id", 123, "image-id", proposer, "timeout-seconds", 20,
                        "ci-repair", Map.of("enabled", true, "workflow-id", 55, "test-profile", profile,
                                "verifier-image-id", verifier, "files", "value.txt")))));
    }

    private PullRequestReview attemptRepair(ReviewLifecycle lifecycle, JdbcFixWorkerAttempts store,
            PullRequestReview review, Admission admission, Status outcome) {
        var observation = UUID.randomUUID();
        observeWorkflow(lifecycle, review, observation, 55, Ci.FAILED);
        var repair = ciRepair(review.pr(), review.headSha(), observation, 55);
        var id = UUID.randomUUID();
        assertEquals(admission, store.reserve(id, repair));
        if (admission == Admission.RESERVED) assertEquals(outcome, store.finish(id, repair, outcome, null));
        return lifecycle.find(review.pr()).orElseThrow();
    }

    private void openRepairFixture(JdbcTemplate jdbc, RepositoryScope scope) {
        jdbc.execute("CREATE ROLE issue36_operator LOGIN PASSWORD 'fix-worker-fixture-only'");
        jdbc.execute("""
                GRANT EXECUTE ON FUNCTION fix_worker_operator_allowed(bigint, bigint, bigint),
                    reserve_ci_repair(uuid, bigint, bigint, integer, text,
                    bigint, text, text, uuid, bigint, text, text, text),
                    finish_ci_repair(uuid, bigint, bigint, integer, text, bigint, text, text),
                    finish_fix_worker_attempt(uuid, bigint, bigint, integer, text, bigint, text, text)
                TO issue36_operator
                """);
        jdbc.update("INSERT INTO installations (installation_id, account_id) VALUES (?, 36)", scope.installationId());
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (?, ?, true)
                """, scope.installationId(), scope.repositoryId());
        jdbc.update("""
                INSERT INTO fix_worker_operators (installation_id, repository_id, database_role, operator_id)
                VALUES (?, ?, 'issue36_operator', 123)
                """, scope.installationId(), scope.repositoryId());
    }

    private void closeRepairFixture(JdbcTemplate jdbc, RepositoryScope scope) {
        for (String table : List.of("fix_worker_attempts", "fix_worker_operators", "pr_domain_events",
                "pr_review_transitions", "pr_review_states", "installation_repositories", "installations")) {
            jdbc.update("DELETE FROM " + table + " WHERE installation_id = ?", scope.installationId());
        }
        jdbc.execute("DROP OWNED BY issue36_operator");
        jdbc.execute("DROP ROLE issue36_operator");
    }

    private Repair ciRepair(PullRequestId pr, String head, UUID observation, long workflow) {
        return new Repair(new Approval(pr, head, 123, "c".repeat(64), "sha256:" + "a".repeat(64)),
                observation, workflow, Diagnosis.TEST_FAILURE, "regression", "sha256:" + "b".repeat(64),
                Set.of("src/main.txt"));
    }

    private PullRequestReview observeWorkflow(ReviewLifecycle lifecycle, PullRequestReview review, UUID id,
            long workflowId, Ci status) {
        var workflow = new CiEvidence.Workflow(workflowId);
        return lifecycle.reconcileCi(review.version(), new CiEvidence(id, review.pr(), review.headSha(),
                Set.of(workflow), List.of(new CiEvidence.Run(workflow, review.headSha(), status)), true));
    }

    private PullRequestReview observeRepairWorkflows(ReviewLifecycle lifecycle, PullRequestReview review, UUID id,
            Ci firstStatus, Ci secondStatus) {
        var first = new CiEvidence.Workflow(55);
        var second = new CiEvidence.Workflow(56);
        return lifecycle.reconcileCi(review.version(), new CiEvidence(id, review.pr(), review.headSha(), Set.of(first, second),
                List.of(new CiEvidence.Run(first, review.headSha(), firstStatus),
                        new CiEvidence.Run(second, review.headSha(), secondStatus)), true));
    }

    private PullRequestReview changeRepairHead(ReviewLifecycle lifecycle, PullRequestReview review, String head) {
        return lifecycle.apply(review.pr(), new ReviewTransition(UUID.randomUUID(), review.version(), review.headSha(),
                ReviewTransition.Action.UPDATE_HEAD, head, repairGates()));
    }

    private ReviewTransition.Gates repairGates() {
        return new ReviewTransition.Gates(true, false, false, false, false, Ci.UNKNOWN);
    }

    @Test
    void v33FixWorkerAuditRemainsProtectedEvenWithLegacyPrivileges() {
        String schema = "fix_worker_upgrade_fixture";
        var jdbc = new JdbcTemplate(dataSource);
        var legacy = new JdbcTemplate(fixWorkerLogin("issue35_legacy"));
        var attempt = UUID.randomUUID();
        jdbc.execute("CREATE ROLE issue35_legacy LOGIN PASSWORD 'fix-worker-fixture-only'");
        jdbc.execute("CREATE ROLE issue35_column_only LOGIN");
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("33").load().migrate();
            jdbc.execute("GRANT USAGE ON SCHEMA fix_worker_upgrade_fixture TO issue35_legacy");
            jdbc.execute("GRANT SELECT, TRUNCATE ON fix_worker_upgrade_fixture.fix_worker_attempts TO issue35_legacy");
            jdbc.execute("GRANT UPDATE (status, finished_at) ON fix_worker_upgrade_fixture.fix_worker_attempts TO issue35_legacy");
            jdbc.execute("GRANT UPDATE (status) ON fix_worker_upgrade_fixture.fix_worker_attempts TO issue35_column_only");
            jdbc.execute("GRANT SELECT (operator_id) ON fix_worker_upgrade_fixture.fix_worker_operators TO issue35_column_only");
            jdbc.execute("GRANT SELECT (archive_sha256) ON fix_worker_upgrade_fixture.fix_worker_attempts TO PUBLIC");
            assertTrue(hasFixWorkerColumnGrant(jdbc, "fix_worker_attempts", "status", "UPDATE"));
            assertTrue(hasFixWorkerColumnGrant(jdbc, "fix_worker_operators", "operator_id", "SELECT"));
            assertTrue(hasFixWorkerColumnGrant(jdbc, "fix_worker_attempts", "archive_sha256", "SELECT"));
            jdbc.update("INSERT INTO fix_worker_upgrade_fixture.installations (installation_id, account_id) VALUES (303, 3)");
            jdbc.update("""
                    INSERT INTO fix_worker_upgrade_fixture.installation_repositories (installation_id, repository_id)
                    VALUES (303, 3003)
                    """);
            jdbc.update("""
                    INSERT INTO fix_worker_upgrade_fixture.pr_review_states (installation_id, repository_id, pr_number, head_sha)
                    VALUES (303, 3003, 1, ?)
                    """, HEAD);
            jdbc.update("""
                    INSERT INTO fix_worker_upgrade_fixture.fix_worker_attempts (attempt_id, installation_id, repository_id,
                        pr_number, head_sha, operator_id, archive_sha256, image_id)
                    VALUES (?, 303, 3003, 1, ?, 123, repeat('c', 64), 'sha256:' || repeat('c', 64))
                    """, attempt, HEAD);
            String visible = "SELECT count(*) FROM fix_worker_upgrade_fixture.fix_worker_attempts";
            assertEquals(1, legacy.queryForObject(visible, Integer.class));

            var latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load();
            assertEquals(LATEST_MIGRATION - 33, latest.migrate().migrationsExecuted);
            // Direct grants are revoked; RLS alone would not stop TRUNCATE.
            assertJdbcState("42501", () -> legacy.queryForObject(visible, Integer.class));
            assertJdbcState("42501", () -> legacy.update("UPDATE fix_worker_upgrade_fixture.fix_worker_attempts SET status = status"));
            assertJdbcState("42501", () -> legacy.execute("TRUNCATE fix_worker_upgrade_fixture.fix_worker_attempts"));
            assertFalse(hasFixWorkerColumnGrant(jdbc, "fix_worker_attempts", "status", "UPDATE"));
            assertFalse(hasFixWorkerColumnGrant(jdbc, "fix_worker_operators", "operator_id", "SELECT"));
            assertFalse(hasFixWorkerColumnGrant(jdbc, "fix_worker_attempts", "archive_sha256", "SELECT"));
            assertTrue(jdbc.queryForObject("""
                    SELECT has_column_privilege(current_user, 'fix_worker_upgrade_fixture.fix_worker_attempts',
                        'status', 'UPDATE')
                    """, Boolean.class));
            assertEquals("RUNNING", jdbc.queryForObject(
                    "SELECT status FROM fix_worker_upgrade_fixture.fix_worker_attempts WHERE attempt_id = ?", String.class, attempt));
            assertNull(jdbc.queryForObject(
                    "SELECT operator_role FROM fix_worker_upgrade_fixture.fix_worker_attempts WHERE attempt_id = ?", String.class, attempt));
            assertTrue(jdbc.queryForObject("SELECT fix_worker_upgrade_fixture.recover_fix_worker_attempt(?)",
                    Boolean.class, attempt));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS fix_worker_upgrade_fixture CASCADE");
            jdbc.execute("DROP ROLE issue35_column_only");
            jdbc.execute("DROP ROLE issue35_legacy");
        }
    }

    private boolean hasFixWorkerColumnGrant(JdbcTemplate jdbc, String table, String column, String access) {
        return jdbc.queryForObject("SELECT has_column_privilege('issue35_column_only', ?, ?, ?)",
                Boolean.class, "fix_worker_upgrade_fixture." + table, column, access);
    }

    private DriverManagerDataSource fixWorkerLogin(String role) {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), role, "fix-worker-fixture-only");
    }

    private void assertJdbcState(String state, Executable action) {
        var failure = assertThrows(DataAccessException.class, action);
        assertEquals(state, assertInstanceOf(SQLException.class, failure.getMostSpecificCause()).getSQLState());
    }

    @Test
    void healthEndpointReportsUpWithPostgres() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(10))
                .GET().build();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertEquals("UP", JsonPath.read(response.body(), "$.status"), response.body());
        }
    }

    @Test
    void dashboardIsDisabledByDefault() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/operator/dashboard/"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(404, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            var owner = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/operator/owner/101/1001/39"));
            assertEquals(404, client.send(owner.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(404, client.send(owner.POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test
    void mcpRouteIsDisabledByDefault() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(404, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test
    void migrationRecordsAllVersionsAndSecondStartupIsNoOp() throws SQLException {
        // Spring Boot migrated this fresh container before creating the context. One row per SQL migration
        // (no BASELINE/SCHEMA row) show Flyway applied each migration rather than adopting a schema.
        String history = "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND type = 'SQL' AND success";
        assertEquals(LATEST_MIGRATION, count("SELECT count(*) FROM flyway_schema_history"));
        assertEquals(1, count(history));
        int checksum = count("SELECT checksum FROM flyway_schema_history WHERE version = '1'");
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '2' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '3' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '4' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '5' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '6' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '11' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '12' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '13' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '14' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '15' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '16' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '17' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '18' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '19' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '20' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '21' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '22' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '23' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '24' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '25' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '26' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '27' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '28' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '29' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '30' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '31' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '32' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '33' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '34' AND type = 'SQL' AND success"));
        assertEquals(1, count("SELECT count(*) FROM flyway_schema_history WHERE version = '35' AND type = 'SQL' AND success"));
        assertTrue(flyway.validateWithResult().validationSuccessful);
        assertTrue(flyway.getConfiguration().isCleanDisabled());
        assertThrows(FlywayException.class, flyway::clean);

        // Boot a second, independent application against the already-migrated database.
        try (var restarted = new SpringApplicationBuilder(PrReviewOrchestratorApplication.class)
                // Command-line arguments outrank application.yaml's ${DB_*} placeholders.
                .run("--server.port=0",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword())) {
            assertTrue(restarted.isRunning());
        }
        assertEquals(LATEST_MIGRATION, count("SELECT count(*) FROM flyway_schema_history"));
        assertEquals(1, count(history));
        assertEquals(checksum, count("SELECT checksum FROM flyway_schema_history WHERE version = '1'"));
    }

    @Test
    void backupRestoresReplayProtectionAndOwnerStop() throws Exception {
        // pg_dump needs committed rows. Keep both databases separate from the rollback-only fixtures.
        var source = recoveryDatabase("drill_source");
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO installations (installation_id, account_id) VALUES (101, 1)");
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (101, 1001, true)
                """);
        jdbc.update("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha)
                VALUES (101, 1001, 7, ?)
                """, HEAD);
        jdbc.update(OWNER_SWITCH, 101, 1001, 7, HEAD, "STOP_REVIEWS");
        jdbc.update("UPDATE owner_grants SET revoked_at = clock_timestamp()");
        String delivery = UUID.randomUUID().toString();
        String event = """
                INSERT INTO inbox_events (id, delivery_id, event_type, event_action, installation_id, repository_id,
                    pr_number, head_sha, payload_sha256, correlation_id, verified_at)
                VALUES (gen_random_uuid(), ?, 'pull_request', 'opened', 101, 1001, 7, ?, ?, gen_random_uuid(), now())
                """;
        jdbc.update(event, delivery, HEAD, "c".repeat(64));
        jdbc.update("""
                INSERT INTO review_requests (id, request_key, installation_id, repository_id, pr_number, head_sha,
                    stage, provider, actor_id, iteration, state, request_trigger, source_delivery_id)
                SELECT gen_random_uuid(), ?, installation_id, repository_id, pr_number, head_sha,
                    'BASELINE', 'codex', 17, 1, 'ATTEMPTED', 'PR_OPENED', id FROM inbox_events
                """, "101/1001/7/" + HEAD + "/BASELINE/codex");
        jdbc.update("""
                INSERT INTO provider_usage_attempts (invocation_id, ordinal, installation_id, repository_id,
                    pr_number, head_sha, provider, model, billing_account, pricing_effective_date, admitted_at,
                    budget_day, max_tokens, max_usd_micros, charged_tokens, charged_usd_micros, outcome)
                VALUES (gen_random_uuid(), 1, 101, 1001, 7, ?, 'fixture', 'test', 'drill', DATE '2026-01-01',
                    TIMESTAMPTZ '2026-01-02 12:00:00+00', DATE '2026-01-02', 100, 200, 100, 200, 'UNKNOWN')
                """, HEAD);

        jdbc.update("INSERT INTO installations (installation_id, account_id, status) VALUES (202, 2, 'SUSPENDED')");
        jdbc.update("""
                INSERT INTO pr_event_subscriptions (id, installation_id, repository_id, callback_sha256, revoked_at)
                VALUES (gen_random_uuid(), 101, 1001, ?, NULL), (gen_random_uuid(), 101, 1001, ?, now())
                """, "e".repeat(64), "f".repeat(64));
        jdbc.update("""
                INSERT INTO repository_review_policy_operators (installation_id, repository_id, database_role, actor_id)
                VALUES (101, 1001, session_user, 1)
                """);
        jdbc.update("""
                INSERT INTO repository_review_policy_versions (installation_id, repository_id, version, stages, providers,
                    require_passing_ci, iteration_cap, held, changed_by, change_kind)
                VALUES (101, 1001, 1, '{}', '{}', true, 0, true, 1, 'PAUSE')
                """);
        jdbc.update("""
                INSERT INTO sandbox_codex_budget_limits (scope_key, usage_unit, capacity, reserved)
                VALUES ('drill', 'review', 5, 2)
                """);
        jdbc.update("""
                INSERT INTO sandbox_codex_budget_reservations (request_key, usage_unit, units)
                SELECT request_key, 'review', 2 FROM review_requests
                """);

        POSTGRES.copyFileToContainer(MountableFile.forHostPath("docs/operations/recovery-check.sql"),
                "/tmp/recovery-check.sql");
        String before = recoverySummary("drill_source");
        assertTrue(before.lines().anyMatch("owner_stops|1"::equals));
        assertTrue(before.lines().anyMatch("2026-01-02|1|100|200|1"::equals));
        for (String line : List.of("active_installations|1", "suspended_installations|1", "revoked_installations|0",
                "held_repositories|1", "unrevoked_subscriptions|1", "sandbox_limits|review|1|5|2",
                "sandbox_reservations|review|1||2")) {
            assertTrue(before.lines().anyMatch(line::equals), line);
        }
        String archive = "/tmp/drill.dump";
        postgresCommand("pg_dump", "-U", POSTGRES.getUsername(), "--format=custom", "--file", archive, "drill_source");
        var target = recoveryDatabase("drill_restored");
        postgresCommand("pg_restore", "-U", POSTGRES.getUsername(), "--exit-on-error", "--single-transaction",
                "-d", "drill_restored", archive);

        assertEquals(before, recoverySummary("drill_restored"));
        var restored = Flyway.configure().dataSource(target).load();
        restored.validate();
        assertEquals(0, restored.migrate().migrationsExecuted);
        var recovered = new JdbcTemplate(target);
        assertEquals(LATEST_MIGRATION, recovered.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class));
        assertTrue(recovered.queryForObject("""
                SELECT s.stopped AND g.revoked_at IS NOT NULL FROM owner_review_switches s
                JOIN owner_actions a USING (command_id) JOIN owner_grants g ON g.id = a.grant_id
                WHERE s.installation_id = 101 AND s.repository_id = 1001
                """, Boolean.class));
        assertEquals("ATTEMPTED", recovered.queryForObject("""
                SELECT r.state FROM review_requests r JOIN inbox_events e ON e.id = r.source_delivery_id
                WHERE e.delivery_id = ? AND r.head_sha = ? AND r.iteration = 1
                """, String.class, delivery, HEAD));
        assertJdbcState("23505", () -> recovered.update(event, delivery, HEAD, "d".repeat(64)));
        assertJdbcState("23505", () -> recovered.update(event, UUID.randomUUID().toString(), HEAD, "c".repeat(64)));

        // Each lost or changed control leaves the row totals intact and must still fail the comparison.
        String summary = recoverySummary("drill_restored");
        for (String change : List.of(
                "UPDATE installations SET status = 'ACTIVE' WHERE installation_id = 202",
                "UPDATE pr_event_subscriptions SET revoked_at = now() WHERE revoked_at IS NULL",
                "UPDATE sandbox_codex_budget_limits SET reserved = 0",
                "UPDATE sandbox_codex_budget_reservations SET units = 1")) {
            assertEquals(1, recovered.update(change), change);
            String changed = recoverySummary("drill_restored");
            assertNotEquals(summary, changed, change);
            summary = changed;
        }
        // A resumed policy must clear the hold even though the paused version stays in the history.
        recovered.update("""
                INSERT INTO repository_review_policy_versions (installation_id, repository_id, version, stages, providers,
                    require_passing_ci, iteration_cap, held, changed_by, change_kind)
                VALUES (101, 1001, 2, '{}', '{}', true, 0, false, 1, 'RESUME')
                """);
        assertTrue(recoverySummary("drill_restored").lines().anyMatch("held_repositories|0"::equals));
    }

    @Test
    void recoveryDatabaseUrlPreservesHostAndQuery() {
        assertEquals("jdbc:postgresql://testdocker:5432/drill_source?loggerLevel=OFF&ApplicationName=/test",
                recoveryDatabaseUrl("jdbc:postgresql://testdocker:5432/test?loggerLevel=OFF&ApplicationName=/test",
                        "drill_source"));
        assertEquals("jdbc:postgresql://[::1]:5432/drill_restored",
                recoveryDatabaseUrl("jdbc:postgresql://[::1]:5432/test", "drill_restored"));
    }

    private String recoveryDatabaseUrl(String jdbcUrl, String name) {
        int queryStart = jdbcUrl.indexOf('?');
        int pathEnd = queryStart < 0 ? jdbcUrl.length() : queryStart;
        int databaseStart = jdbcUrl.lastIndexOf('/', pathEnd) + 1;
        return jdbcUrl.substring(0, databaseStart) + name + jdbcUrl.substring(pathEnd);
    }

    private DataSource recoveryDatabase(String name) throws Exception {
        postgresCommand("createdb", "-U", POSTGRES.getUsername(), "--template=template0", name);
        String url = recoveryDatabaseUrl(POSTGRES.getJdbcUrl(), name);
        return new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private String recoverySummary(String name) throws Exception {
        return postgresCommand("psql", "-XqAt", "-U", POSTGRES.getUsername(), "-d", name,
                "-f", "/tmp/recovery-check.sql");
    }

    private String postgresCommand(String... command) throws Exception {
        var result = POSTGRES.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout();
    }

    @Test
    void v1DatabaseUpgradesWithoutRewritingLegacyInboxEvidence() throws SQLException {
        String schema = "upgrade_fixture";
        try {
            var v1 = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .target("1").load();
            v1.migrate();
            new JdbcTemplate(dataSource).update("""
                    INSERT INTO upgrade_fixture.inbox_events
                        (id, delivery_id, event_type, installation_id, repository_id, payload_sha256, correlation_id, verified_at)
                    VALUES (?, ?, 'pull_request', 101, 1001, ?, ?, now())
                    """, UUID.randomUUID(), UUID.randomUUID().toString(), "c".repeat(64), UUID.randomUUID());
            var latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load();
            assertEquals(LATEST_MIGRATION - 1, latest.migrate().migrationsExecuted);
            assertTrue(latest.validateWithResult().validationSuccessful);
            assertEquals(1, new JdbcTemplate(dataSource).queryForObject("""
                    SELECT count(*) FROM upgrade_fixture.inbox_events
                    WHERE payload_sha256 = ? AND event_action IS NULL AND pr_number IS NULL
                    """, Integer.class, "c".repeat(64)));
        } finally {
            new JdbcTemplate(dataSource).execute("DROP SCHEMA IF EXISTS upgrade_fixture CASCADE");
        }
    }

    @Test
    void v3JournalUpgradesWithoutLosingEvidenceAndAcceptsOnlySanitizedCodes() {
        String schema = "dispatch_upgrade_fixture";
        var jdbc = new JdbcTemplate(dataSource);
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("3").load().migrate();
            UUID work = UUID.randomUUID();
            UUID correlation = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO dispatch_upgrade_fixture.queue_transitions
                        (queue, work_id, correlation_id, attempt, outcome, error_code)
                    VALUES ('INBOX', ?, ?, 1, 'RETRY', 'INTERNAL_ERROR')
                    """, work, correlation);
            var latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load();
            assertEquals(LATEST_MIGRATION - 3, latest.migrate().migrationsExecuted);
            assertTrue(latest.validateWithResult().validationSuccessful);
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM dispatch_upgrade_fixture.queue_transitions
                    WHERE work_id = ? AND correlation_id = ? AND error_code = 'INTERNAL_ERROR'
                    """, Integer.class, work, correlation));
            jdbc.update("""
                    INSERT INTO dispatch_upgrade_fixture.queue_transitions
                        (queue, work_id, correlation_id, attempt, outcome, error_code)
                    VALUES ('INBOX', ?, ?, 2, 'RETRY', 'AUTHORIZATION_UNAVAILABLE')
                    """, work, correlation);
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc.update("""
                    INSERT INTO dispatch_upgrade_fixture.queue_transitions
                        (queue, work_id, correlation_id, attempt, outcome, error_code)
                    VALUES ('INBOX', ?, ?, 3, 'RETRY', 'arbitrary-provider-error-text')
                    """, work, correlation));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS dispatch_upgrade_fixture CASCADE");
        }
    }

    @Test
    void v18TransitionsSurviveTheEventOutboxUpgradeWithoutReplay() {
        String schema = "event_upgrade_fixture";
        var jdbc = new JdbcTemplate(dataSource);
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("18").load().migrate();
            jdbc.update("INSERT INTO event_upgrade_fixture.installations (installation_id, account_id) VALUES (101, 1)");
            jdbc.update("""
                    INSERT INTO event_upgrade_fixture.installation_repositories (installation_id, repository_id)
                    VALUES (101, 1001)
                    """);
            jdbc.update("""
                    INSERT INTO event_upgrade_fixture.pr_review_states
                        (installation_id, repository_id, pr_number, head_sha, version, state)
                    VALUES (101, 1001, 7, ?, 1, 'WAITING_FOR_REVIEW')
                    """, HEAD);
            var transition = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO event_upgrade_fixture.pr_review_transitions (installation_id, repository_id,
                        pr_number, transition_id, expected_version, expected_head_sha, action,
                        resulting_version, resulting_head_sha, resulting_state)
                    VALUES (101, 1001, 7, ?, 0, ?, 'MARK_READY', 1, ?, 'WAITING_FOR_REVIEW')
                    """, transition, HEAD, HEAD);
            var latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load();
            assertEquals(LATEST_MIGRATION - 18, latest.migrate().migrationsExecuted);
            assertEquals(transition, jdbc.queryForObject(
                    "SELECT transition_id FROM event_upgrade_fixture.pr_review_transitions", UUID.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM event_upgrade_fixture.pr_domain_events", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM event_upgrade_fixture.pr_event_deliveries", Integer.class));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS event_upgrade_fixture CASCADE");
        }
    }

    @Test
    void v31ReviewRequestsKeepTheirStateWithoutFabricatingGuidance() {
        String schema = "guidance_upgrade_fixture";
        var jdbc = new JdbcTemplate(dataSource);
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("31").load().migrate();
            jdbc.update("INSERT INTO guidance_upgrade_fixture.installations (installation_id, account_id) VALUES (101, 1)");
            jdbc.update("INSERT INTO guidance_upgrade_fixture.installation_repositories (installation_id, repository_id) VALUES (101, 1001)");
            var request = UUID.randomUUID();
            var legacy = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO guidance_upgrade_fixture.review_requests
                        (id, request_key, installation_id, repository_id, pr_number, head_sha, stage, provider,
                         actor_id, state, iteration, request_trigger)
                    VALUES (?, ?, 101, 1001, 7, ?, 'DEEP', 'openai', 1, 'ATTEMPTED', 2, 'APPROVED_DEEP_REVIEW'),
                           (?, ?, 101, 1001, 7, ?, 'BASELINE', 'codex', 1, 'ATTEMPTED', 1, NULL)
                    """, request, "101/1001/7/" + HEAD + "/DEEP/openai", HEAD,
                    legacy, "101/1001/7/" + HEAD + "/BASELINE/codex", HEAD);

            var latest = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load();
            assertEquals(LATEST_MIGRATION - 31, latest.migrate().migrationsExecuted);
            assertEquals(2, jdbc.queryForObject("""
                    SELECT count(*) FROM guidance_upgrade_fixture.review_requests
                    WHERE id IN (?, ?) AND state = 'ATTEMPTED' AND deep_guidance IS NULL
                    """, Integer.class, request, legacy));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc.update("""
                    UPDATE guidance_upgrade_fixture.review_requests SET deep_guidance = '{}'::jsonb WHERE id = ?
                    """, legacy));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS guidance_upgrade_fixture CASCADE");
        }
    }

    @Test
    void deliveryCommandAndCycleKeysRejectReplays() throws SQLException {
        String delivery = UUID.randomUUID().toString();
        insertEvent(UUID.randomUUID(), delivery);
        reject("23505", () -> insertEvent(UUID.randomUUID(), delivery));

        String key = "101/1001/7/" + HEAD + "/BASELINE/fixture-provider";
        insertCommand(UUID.randomUUID(), key, HEAD);
        reject("23505", () -> insertCommand(UUID.randomUUID(), key, HEAD));
        reject("23505", () -> execute("""
                INSERT INTO review_cycles (id, installation_id, repository_id, pr_number, head_sha, stage, review_provider)
                VALUES (?, 101, 1001, 7, ?, 'BASELINE', 'fixture-provider')
                """, UUID.randomUUID(), HEAD));
    }

    @Test
    void referencesRejectForeignInstallationsRepositoriesAndSha() throws SQLException {
        UUID finding = insertFinding("ISSUE_COMMENT", null);
        reject("23503", () -> execute("UPDATE findings SET installation_id = 202 WHERE id = ?", finding));
        reject("23503", () -> execute("UPDATE findings SET repository_id = 2002 WHERE id = ?", finding));
        reject("23503", () -> execute("UPDATE findings SET reviewed_sha = ? WHERE id = ?", NEXT_HEAD, finding));
        reject("23503", () -> insertCommand(UUID.randomUUID(), "stale", NEXT_HEAD));
        reject("23503", () -> execute("UPDATE review_cycles SET repository_id = 9999 WHERE id = ?", cycleId));


        UUID audit = UUID.randomUUID();
        insertAudit(audit);
        reject("23503", () -> execute("UPDATE audit_entries SET installation_id = 202 WHERE id = ?", audit));
        reject("23514", () -> execute("UPDATE audit_entries SET head_sha = NULL WHERE id = ?", audit));
    }

    @Test
    void generalCommentsAndThreadResolutionRemainSeparateFromVerifiedFixes() throws SQLException {
        UUID general = insertFinding("ISSUE_COMMENT", null);
        UUID second = insertFinding("ISSUE_COMMENT", null);
        reject("23505", () -> execute(
                "UPDATE findings SET source_id = (SELECT source_id FROM findings WHERE id = ?) WHERE id = ?", general, second));
        execute("""
                UPDATE findings SET source_id = (SELECT source_id FROM findings WHERE id = ?), source_ordinal = 1
                WHERE id = ?
                """, general, second);
        reject("23514", () -> execute("UPDATE findings SET disposition_actor = 'fixture-reviewer' WHERE id = ?", general));
        execute("UPDATE findings SET status = 'ACKNOWLEDGED' WHERE id = ?", second);
        assertEquals(1, count("SELECT count(*) FROM findings WHERE id = ? AND status = 'OPEN'", general));
        reject("23514", () -> execute("UPDATE findings SET thread_resolved = true WHERE id = ?", general));
        reject("23514", () -> execute("UPDATE findings SET thread_id = 'unexpected-thread' WHERE id = ?", general));
        reject("23514", () -> insertFinding("REVIEW_THREAD", null));

        UUID inline = insertFinding("REVIEW_THREAD", "fixture-thread");
        execute("UPDATE findings SET thread_resolved = true WHERE id = ?", inline);
        assertEquals(1, count("SELECT count(*) FROM findings WHERE thread_resolved AND status = 'OPEN'"));
        reject("23514", () -> execute("UPDATE findings SET status = 'VERIFIED_FIXED' WHERE id = ?", inline));
        reject("23514", () -> execute("""
                UPDATE findings SET status = 'VERIFIED_FIXED', disposition_actor = 'fixture-reviewer',
                    disposition_reason = 'Rechecked changed code' WHERE id = ?
                """, inline));
        String verify = """
                UPDATE findings SET status = 'VERIFIED_FIXED', evidence_sha = ?, verified_at = now(),
                    disposition_actor = 'fixture-reviewer', disposition_reason = 'Rechecked changed code' WHERE id = ?
                """;
        reject("23514", () -> execute(verify, HEAD, inline));
        execute(verify, NEXT_HEAD, inline);
        assertEquals(1, count("SELECT count(*) FROM findings WHERE status = 'VERIFIED_FIXED'"));
        reject("23514", () -> execute("UPDATE findings SET status = 'OPEN' WHERE id = ?", inline));
        execute("""
                UPDATE findings SET status = 'OPEN', evidence_sha = NULL, verified_at = NULL,
                    disposition_actor = NULL, disposition_reason = NULL WHERE id = ?
                """, inline);
    }

    @Test
    void retryBoundsAndEvidenceFormatsRejectInvalidData() throws SQLException {
        UUID command = UUID.randomUUID();
        insertCommand(command, "bounded-command", HEAD);
        reject("23514", () -> execute("UPDATE outbox_commands SET attempts = -1 WHERE id = ?", command));
        reject("23514", () -> execute("UPDATE outbox_commands SET attempts = max_attempts + 1 WHERE id = ?", command));
        reject("23514", () -> execute("UPDATE outbox_commands SET max_attempts = 0 WHERE id = ?", command));
        UUID event = UUID.randomUUID();
        insertEvent(event, UUID.randomUUID().toString());
        reject("23514", () -> execute("UPDATE inbox_events SET attempts = max_attempts + 1 WHERE id = ?", event));
        reject("23514", () -> execute("UPDATE inbox_events SET payload_sha256 = 'not-a-digest' WHERE id = ?", event));
        reject("23514", () -> execute("UPDATE review_cycles SET head_sha = 'main' WHERE id = ?", cycleId));
        reject("23514", () -> execute("UPDATE review_cycles SET iteration = 0 WHERE id = ?", cycleId));
    }

    @Test
    void processingRequiresLeaseAndTerminalStatusRequiresTimestamp() throws SQLException {
        UUID event = UUID.randomUUID();
        insertEvent(event, UUID.randomUUID().toString());
        reject("23514", () -> execute("UPDATE inbox_events SET status = 'PROCESSING' WHERE id = ?", event));
        execute("""
                UPDATE inbox_events SET status = 'PROCESSING', attempts = 1, locked_by = 'fixture-worker',
                    locked_until = now() + interval '1 minute' WHERE id = ?
                """, event);
        assertEquals(1, count("SELECT count(*) FROM inbox_events WHERE status = 'PROCESSING' AND locked_until < now() + interval '2 minutes'"));
        reject("23514", () -> execute("UPDATE inbox_events SET status = 'PROCESSED' WHERE id = ?", event));
        reject("23514", () -> execute("UPDATE inbox_events SET processed_at = now() WHERE id = ?", event));
        execute("UPDATE inbox_events SET status = 'PROCESSED', processed_at = now() WHERE id = ?", event);

        UUID command = UUID.randomUUID();
        insertCommand(command, "leased-command", HEAD);
        reject("23514", () -> execute("UPDATE outbox_commands SET status = 'PROCESSING' WHERE id = ?", command));
        reject("23514", () -> execute("UPDATE outbox_commands SET status = 'SUCCEEDED' WHERE id = ?", command));
        execute("UPDATE outbox_commands SET status = 'SUCCEEDED', completed_at = now() WHERE id = ?", command);
    }

    @Test
    void updatedAtIsMaintainedByTrigger() throws SQLException {
        String stale = "2000-01-01T00:00:00Z";
        execute("UPDATE installations SET updated_at = ?::timestamptz WHERE installation_id = 101", stale);
        execute("UPDATE review_cycles SET updated_at = ?::timestamptz WHERE id = ?", stale, cycleId);
        UUID finding = insertFinding("ISSUE_COMMENT", null);
        execute("UPDATE findings SET updated_at = ?::timestamptz WHERE id = ?", stale, finding);
        // The trigger overrides even explicit values, so every UPDATE path refreshes updated_at.
        assertEquals(0, count("SELECT count(*) FROM installations WHERE installation_id = 101 AND updated_at <= ?::timestamptz", stale));
        assertEquals(0, count("SELECT count(*) FROM review_cycles WHERE id = ? AND updated_at <= ?::timestamptz", cycleId, stale));
        assertEquals(0, count("SELECT count(*) FROM findings WHERE id = ? AND updated_at <= ?::timestamptz", finding, stale));
    }

    @Test
    void inboxRecordsUnknownOrInstallationLevelEventsAndAuditNeedsNoRepository() throws SQLException {
        execute("""
                INSERT INTO inbox_events (id, delivery_id, event_type, installation_id, payload_sha256, correlation_id, verified_at)
                VALUES (?, ?, 'installation', 101, ?, ?, now())
                """, UUID.randomUUID(), UUID.randomUUID().toString(), "c".repeat(64), UUID.randomUUID());
        execute("""
                INSERT INTO audit_entries (id, installation_id, correlation_id, actor, action, outcome)
                VALUES (?, 101, ?, 'fixture-operator', 'INSTALLATION_SUSPENDED', 'RECORDED')
                """, UUID.randomUUID(), UUID.randomUUID());
        // Verified deliveries are recorded before membership exists (e.g. installation.created, out-of-order events).
        execute("""
                INSERT INTO inbox_events (id, delivery_id, event_type, installation_id, repository_id, payload_sha256,
                    correlation_id, verified_at)
                VALUES (?, ?, 'pull_request', 303, 9999, ?, ?, now())
                """, UUID.randomUUID(), UUID.randomUUID().toString(), "c".repeat(64), UUID.randomUUID());
        assertEquals(1, count("SELECT count(*) FROM inbox_events WHERE repository_id IS NULL"));
        assertEquals(1, count("SELECT count(*) FROM inbox_events WHERE installation_id = 303"));
        assertEquals(1, count("SELECT count(*) FROM audit_entries WHERE repository_id IS NULL"));
    }

    @Test
    void operatorDashboardRunsInPsqlAgainstTheMigratedDatabase() throws Exception {
        String dashboardPath = "/tmp/review-observability-dashboard.sql";
        POSTGRES.copyFileToContainer(MountableFile.forHostPath(
                "docs/development/review-observability-dashboard.sql"), dashboardPath);
        var dashboard = POSTGRES.execInContainer("psql", "-X", "-U", POSTGRES.getUsername(),
                "-d", POSTGRES.getDatabaseName(), "-f", dashboardPath);
        assertEquals(0, dashboard.getExitCode(), dashboard.getStderr());
        assertTrue(dashboard.getStdout().contains("p95_processing_ms"));
        assertTrue(dashboard.getStdout().contains("Operator alerts"));
    }

    @Test
    void orphanAlertsFollowTheLatestPolicyForTheWaitingReviewStage() throws SQLException {
        execute("UPDATE installation_repositories SET enabled = true WHERE installation_id = 101 AND repository_id = 1001");
        execute("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha, state, baseline_clean_sha, created_at)
                VALUES (101, 1001, 7, ?, 'WAITING_FOR_REVIEW', NULL, now() - interval '2 hours'),
                       (101, 1001, 8, ?, 'DEEP_REVIEW', ?, now() - interval '2 hours')
                """, HEAD, HEAD, HEAD);
        assertEquals(0, orphanAlertCount(), "unconfigured repository");

        appendAlertPolicy(1, "BASELINE", new String[] {"codex"}, 6);
        assertEquals(1, orphanAlertCount());
        assertEquals(1, count("""
                SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW' AND pr_number = 7
                """));
        execute(OWNER_SWITCH, 101, 1001, 7, HEAD, "STOP_REVIEWS");
        assertEquals(0, orphanAlertCount(), "owner emergency stop");
        execute(OWNER_SWITCH, 101, 1001, 7, HEAD, "RESTORE_REVIEWS");
        assertEquals(1, orphanAlertCount());

        appendAlertPolicy(2, "DEEP", new String[0], 6);
        assertEquals(0, orphanAlertCount(), "no provider");
        appendAlertPolicy(3, "DEEP", new String[] {"codex"}, 0);
        assertEquals(0, orphanAlertCount(), "zero iteration cap");

        appendAlertPolicy(4, "DEEP", new String[] {"codex"}, 6);
        assertEquals(1, orphanAlertCount());
        assertEquals(1, count("""
                SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW' AND pr_number = 8
                """));
    }

    @Test
    void orphanAlertRespectsExhaustedRepositoryIterationCap() throws SQLException {
        trackOverdueReview(NEXT_HEAD);
        appendAlertPolicy(1, "BASELINE", new String[] {"fixture-provider"}, 2);
        insertAlertRequest("c".repeat(40), 1, "NOT_SENT", null);
        assertEquals(1, orphanAlertCount());

        UUID command = UUID.randomUUID();
        insertCommand(command, "unreserved-alert-slot", HEAD);
        assertEquals(0, orphanAlertCount(), "unreserved command and retained request fill the cap");

        execute("UPDATE outbox_commands SET status = 'CANCELLED', completed_at = now() WHERE id = ?", command);
        assertEquals(1, orphanAlertCount(), "cancelled command releases its tentative slot");
    }

    @Test
    void orphanAlertRespectsLoweredIterationCap() throws SQLException {
        trackOverdueReview(NEXT_HEAD);
        appendAlertPolicy(1, "BASELINE", new String[] {"fixture-provider"}, 6);
        insertAlertRequest(HEAD, 1, "NOT_SENT", null);
        insertAlertRequest("c".repeat(40), 2, "NOT_SENT", null);
        assertEquals(1, orphanAlertCount());

        appendAlertPolicy(2, "BASELINE", new String[] {"fixture-provider"}, 2);
        assertEquals(0, orphanAlertCount());
    }

    @Test
    void orphanAlertReturnsWhenIterationCapacityIsRestored() throws SQLException {
        trackOverdueReview(NEXT_HEAD);
        appendAlertPolicy(1, "BASELINE", new String[] {"fixture-provider"}, 1);
        UUID command = UUID.randomUUID();
        insertCommand(command, "linked-alert-slot", HEAD);
        insertAlertRequest(HEAD, 1, "ATTEMPTED", command);
        assertEquals(0, orphanAlertCount());

        appendAlertPolicy(2, "BASELINE", new String[] {"fixture-provider"}, 2);
        assertEquals(1, orphanAlertCount(), "the linked command and retained request consume one slot");
    }

    @Test
    void orphanAlertKeepsStalledCurrentWorkVisibleAtTheIterationCap() throws SQLException {
        trackOverdueReview(HEAD);
        appendAlertPolicy(1, "BASELINE", new String[] {"fixture-provider"}, 1);
        UUID command = UUID.randomUUID();
        insertCommand(command, "stalled-alert-slot", HEAD);
        assertEquals(0, orphanAlertCount(), "freshly scheduled work");

        execute("UPDATE outbox_commands SET available_at = now() - interval '2 hours' WHERE id = ?", command);
        assertEquals(1, orphanAlertCount(), "overdue command owns a slot");

        insertAlertRequest(HEAD, 1, "ATTEMPTED", command);
        execute("UPDATE outbox_commands SET status = 'DEAD', completed_at = now() WHERE id = ?", command);
        assertEquals(1, orphanAlertCount(), "overdue request owns a slot");

        appendAlertPolicy(2, "BASELINE", new String[] {"fixture-provider"}, 0);
        assertEquals(1, orphanAlertCount(), "lowering the cap to zero does not settle an already attempted review");
    }

    private static final String OWNER_SWITCH = """
            WITH g AS (
                INSERT INTO owner_grants (token_sha256, actor_id, installation_id, repository_id, expires_at)
                SELECT encode(sha256(convert_to(gen_random_uuid()::text, 'UTF8')), 'hex'), 17, ?, ?,
                    clock_timestamp() + interval '10 minutes'
                RETURNING *
            )
            INSERT INTO owner_actions (command_id, grant_id, actor_id, installation_id, repository_id, pr_number,
                head_sha, head_version, action, reason, target_id, outcome)
            SELECT gen_random_uuid(), id, actor_id, installation_id, repository_id, ?, ?, 0, ?, 'Fixture',
                gen_random_uuid(), 'APPLIED' FROM g
            """;

    private void trackOverdueReview(String sha) throws SQLException {
        execute("UPDATE installation_repositories SET enabled = true WHERE installation_id = 101 AND repository_id = 1001");
        execute("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha, state, created_at)
                VALUES (101, 1001, 7, ?, 'WAITING_FOR_REVIEW', now() - interval '2 hours')
                """, sha);
    }

    private void insertAlertRequest(String sha, int iteration, String state, UUID command) throws SQLException {
        execute("""
                INSERT INTO review_requests (id, request_key, installation_id, repository_id, pr_number, head_sha,
                    stage, provider, actor_id, iteration, state, planned_command_id, created_at, completed_at)
                VALUES (gen_random_uuid(), ?, 101, 1001, 7, ?, 'BASELINE', 'fixture-provider', 1, ?, ?, ?,
                    now() - interval '2 hours', CASE WHEN ? = 'NOT_SENT' THEN now() - interval '2 hours' END)
                """, "101/1001/7/" + sha + "/BASELINE/fixture-provider", sha, iteration, state, command, state);
    }

    private void appendAlertPolicy(int version, String stage, String[] providers, int cap) throws SQLException {
        execute("""
                INSERT INTO repository_review_policy_operators (installation_id, repository_id, database_role, actor_id)
                VALUES (101, 1001, session_user, 1) ON CONFLICT DO NOTHING
                """);
        execute("""
                INSERT INTO repository_review_policy_versions (installation_id, repository_id, version, stages, providers,
                    require_passing_ci, iteration_cap, held, changed_by, change_kind)
                VALUES (101, 1001, ?, ARRAY[?]::text[], ?, false, ?, false, 1, 'CONFIGURE')
                """, version, stage, connection.createArrayOf("text", providers), cap);
    }

    private int orphanAlertCount() throws SQLException {
        return count("SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW'");
    }

    @Test
    void observerCanSeeOnlyAllowlistedTerminalReasonsForPoisonInboxAndOutboxWork() throws SQLException {
        UUID inbox = UUID.randomUUID();
        UUID outbox = UUID.randomUUID();
        var unsafe = "private-error-source-fixture";
        insertEvent(inbox, UUID.randomUUID().toString());
        insertCommand(outbox, "poison-observability-fixture", HEAD);
        execute("""
                UPDATE inbox_events SET status = 'DEAD', attempts = 1, processed_at = now(), last_error_code = ? WHERE id = ?
                """, unsafe, inbox);
        execute("""
                UPDATE outbox_commands SET command_type = 'FIX', status = 'DEAD', attempts = 5,
                    completed_at = now(), last_error_code = ? WHERE id = ?
                """, unsafe, outbox);
        execute("""
                INSERT INTO queue_transitions (queue, work_id, correlation_id, attempt, outcome, error_code)
                SELECT 'INBOX', id, correlation_id, attempts, 'DEAD', 'INVALID_EVENT' FROM inbox_events WHERE id = ?
                UNION ALL
                SELECT 'OUTBOX', id, correlation_id, attempts, 'DEAD', 'LEASE_EXHAUSTED' FROM outbox_commands WHERE id = ?
                """, inbox, outbox);
        execute("CREATE ROLE review_poison_observer_fixture NOLOGIN");
        execute("GRANT SELECT ON operator_review_alerts TO review_poison_observer_fixture");
        execute("SET LOCAL ROLE review_poison_observer_fixture");
        try {
            assertEquals(1, count("""
                    SELECT count(*) FROM operator_review_alerts
                    WHERE alert = 'POISON_EVENT' AND alert_key = ? AND reason = 'INVALID_EVENT'
                    """, "inbox:" + inbox));
            assertEquals(1, count("""
                    SELECT count(*) FROM operator_review_alerts
                    WHERE alert = 'POISON_EVENT' AND alert_key = ? AND reason = 'LEASE_EXHAUSTED'
                    """, "command:" + outbox));
            assertEquals(0, count("SELECT count(*) FROM operator_review_alerts WHERE reason = ?", unsafe));
            reject("42501", () -> count("SELECT count(*) FROM queue_transitions"));
        } finally {
            execute("RESET ROLE");
        }
    }

    @Test
    void operatorViewsExposeSafeEvidenceAndAlertOnlyWhenCurrentReviewWorkIsOverdue() throws SQLException {
        UUID delivery = UUID.randomUUID();
        UUID correlation = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        var sensitive = "private-fixture-source-and-credential-marker";
        execute("UPDATE installation_repositories SET enabled = true WHERE installation_id = 101 AND repository_id = 1001");
        appendAlertPolicy(1, "BASELINE", new String[] {"fixture-provider"}, 6);
        execute("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha, state, created_at)
                VALUES (101, 1001, 7, ?, 'WAITING_FOR_REVIEW', now() - interval '2 hours')
                """, HEAD);
        execute("""
                INSERT INTO inbox_events (id, delivery_id, event_type, event_action, installation_id, repository_id,
                    pr_number, head_sha, payload_sha256, correlation_id, verified_at, received_at, status, processed_at, payload_ref)
                VALUES (?, ?, 'pull_request', 'opened', 101, 1001, 7, ?, ?, ?, now() - interval '5 seconds',
                    now() - interval '5 seconds', 'DEAD', now(), ?)
                """, UUID.randomUUID(), delivery.toString(), NEXT_HEAD, "c".repeat(64), correlation, sensitive);
        insertCommand(command, "observability-fixture", HEAD);
        execute("UPDATE outbox_commands SET correlation_id = ?, payload_ref = ?, available_at = now() + interval '2 hours' WHERE id = ?",
                correlation, sensitive, command);
        UUID finding = insertFinding("REVIEW", null);
        execute("UPDATE findings SET body_ref = ? WHERE id = ?", sensitive, finding);

        assertEquals(0, count("SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW'"));
        execute("UPDATE outbox_commands SET available_at = now() - interval '2 hours' WHERE id = ?", command);
        assertEquals(1, count("SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW' AND head_sha = ?", HEAD));
        execute("UPDATE installation_repositories SET enabled = false WHERE installation_id = 101 AND repository_id = 1001");
        assertEquals(0, count("SELECT count(*) FROM operator_review_alerts WHERE alert = 'ORPHANED_REVIEW'"));

        execute("CREATE ROLE review_observability_fixture NOLOGIN");
        execute("GRANT SELECT ON operator_review_actions, operator_review_alerts, operator_github_deliveries, "
                + "operator_finding_counts TO review_observability_fixture");
        execute("SET LOCAL ROLE review_observability_fixture");
        try {
            assertEquals(1, count("""
                    SELECT count(*) FROM operator_review_actions
                    WHERE command_id = ? AND correlation_id = ? AND delivery_id = ? AND head_sha = ? AND delivery_head_sha = ?
                    """, command, correlation, delivery.toString(), HEAD, NEXT_HEAD));
            assertEquals(5000, count("SELECT processing_ms FROM operator_github_deliveries WHERE correlation_id = ?", correlation));
            assertEquals(1, count("""
                    SELECT count(*) FROM operator_review_alerts WHERE alert = 'POISON_EVENT' AND correlation_id = ? AND reason = 'DEAD'
                    """, correlation));
            assertEquals(1, count("SELECT findings FROM operator_finding_counts WHERE cycle_id = ?", cycleId));
            for (String view : new String[] {"operator_review_actions", "operator_review_alerts",
                    "operator_github_deliveries", "operator_finding_counts"}) {
                assertEquals(0, count("SELECT count(*) FROM " + view + " v WHERE row_to_json(v)::text LIKE ?", "%" + sensitive + "%"));
            }
            reject("42501", () -> count("SELECT count(*) FROM inbox_events"));
            reject("42501", () -> count("SELECT count(*) FROM provider_usage_attempts"));
            reject("42501", () -> execute("UPDATE operator_github_deliveries SET status = 'PENDING' WHERE correlation_id = ?", correlation));
        } finally {
            execute("RESET ROLE");
        }
    }

    @Test
    void eventCommandAndAuditWritesRollbackTogether() throws SQLException {
        UUID event = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        UUID audit = UUID.randomUUID();
        insertEvent(event, UUID.randomUUID().toString());
        insertCommand(command, "transaction-fixture", HEAD);
        insertAudit(audit);
        assertEquals(1, count("SELECT count(*) FROM inbox_events WHERE id = ?", event));
        assertEquals(1, count("SELECT count(*) FROM outbox_commands WHERE id = ?", command));
        assertEquals(1, count("SELECT count(*) FROM audit_entries WHERE id = ?", audit));
        connection.rollback();
        try (var independent = dataSource.getConnection(); var statement = independent.createStatement()) {
            for (String table : new String[] {"inbox_events", "outbox_commands", "audit_entries"}) {
                try (var result = statement.executeQuery("SELECT count(*) FROM " + table)) {
                    result.next();
                    assertEquals(0, result.getInt(1), table);
                }
            }
        }
    }

    private void insertEvent(UUID id, String delivery) throws SQLException {
        execute("""
                INSERT INTO inbox_events (id, delivery_id, event_type, installation_id, repository_id,
                    head_sha, payload_sha256, correlation_id, verified_at)
                VALUES (?, ?, 'pull_request', 101, 1001, ?, ?, ?, now())
                """, id, delivery, HEAD, "c".repeat(64), UUID.randomUUID());
    }

    private void insertCommand(UUID id, String key, String sha) throws SQLException {
        execute("""
                INSERT INTO outbox_commands (id, command_key, review_cycle_id, installation_id, repository_id,
                    expected_head_sha, command_type, target_provider, correlation_id)
                VALUES (?, ?, ?, 101, 1001, ?, 'REQUEST_REVIEW', 'fixture-provider', ?)
                """, id, key, cycleId, sha, UUID.randomUUID());
    }

    private UUID insertFinding(String kind, String thread) throws SQLException {
        UUID id = UUID.randomUUID();
        execute("""
                INSERT INTO findings (id, review_cycle_id, installation_id, repository_id, reviewed_sha,
                    source_provider, source_kind, source_id, thread_id)
                VALUES (?, ?, 101, 1001, ?, 'fixture-provider', ?, ?, ?)
                """, id, cycleId, HEAD, kind, UUID.randomUUID().toString(), thread);
        return id;
    }

    private void insertAudit(UUID id) throws SQLException {
        execute("""
                INSERT INTO audit_entries (id, installation_id, repository_id, review_cycle_id, head_sha,
                    correlation_id, actor, action, outcome)
                VALUES (?, 101, 1001, ?, ?, ?, 'fixture-operator', 'REVIEW_REQUESTED', 'QUEUED')
                """, id, cycleId, HEAD, UUID.randomUUID());
    }

    private void execute(String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        }
    }

    private int count(String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private void reject(String sqlState, SqlAction action) throws SQLException {
        var savepoint = connection.setSavepoint();
        SQLException failure = assertThrows(SQLException.class, action::run);
        connection.rollback(savepoint);
        connection.releaseSavepoint(savepoint);
        assertEquals(sqlState, failure.getSQLState(), failure.getMessage());
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }
}
