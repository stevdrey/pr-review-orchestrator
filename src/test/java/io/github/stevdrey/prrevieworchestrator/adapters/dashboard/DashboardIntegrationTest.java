package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.util.StringUtils.countOccurrencesOf;

import io.github.stevdrey.prrevieworchestrator.PrReviewOrchestratorApplication;
import io.github.stevdrey.prrevieworchestrator.domain.Sha256;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = PrReviewOrchestratorApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DashboardIntegrationTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String TOKEN = "e".repeat(64);
    private static final String DIGEST = Sha256.hex(TOKEN.getBytes(StandardCharsets.US_ASCII));
    private static final String AUTH = basic("17:" + TOKEN);
    private static final String HEAD = "ab182cdd".repeat(5);
    private static final String OTHER = "d".repeat(64);

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(Objects.requireNonNull(
            System.getProperty("test.postgres.image"))).asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("orchestrator.github.repositories.101[0]", () -> "1001");
        registry.add("orchestrator.github.repositories.101[1]", () -> "1002");
        registry.add("orchestrator.github.repositories.202[0]", () -> "1001");
        registry.add("orchestrator.dashboard.enabled", () -> "true");
    }

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;

    @AfterAll
    static void closeClient() {
        CLIENT.close();
    }

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE installations, inbox_events CASCADE");
        jdbc.update("INSERT INTO installations (installation_id, account_id) VALUES (101, 1), (202, 2)");
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (101, 1001, true), (101, 1002, true), (101, 1003, true), (202, 1001, true)
                """);
        jdbc.update("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha, state, ci_status)
                VALUES (101, 1001, 38, ?, 'ACTION_REQUIRED', 'FAILED'),
                    (101, 1002, 38, ?, 'NEW', 'UNKNOWN'), (202, 1001, 38, ?, 'NEW', 'UNKNOWN')
                """, HEAD, OTHER, OTHER);
        grant(101, 1001);
    }

    @Test
    void showsCurrentStateEffectiveFindingsScopedLedgerAndAlertsWithoutSecrets() throws Exception {
        jdbc.update("""
                INSERT INTO review_cycles (id, installation_id, repository_id, pr_number, head_sha, stage, review_provider)
                VALUES (gen_random_uuid(), 101, 1001, 38, ?, 'BASELINE', 'private-provider'),
                       (gen_random_uuid(), 101, 1001, 38, repeat('b',40), 'BASELINE', 'private-provider')
                """, HEAD);
        jdbc.update("""
                INSERT INTO findings (id, review_cycle_id, installation_id, repository_id, reviewed_sha, source_provider,
                    source_kind, source_id, thread_id, thread_resolved, severity, body_ref)
                SELECT gen_random_uuid(), id, 101, 1001, head_sha, 'private-provider',
                    'REVIEW_THREAD', 'private-id', 'private-thread', true, 'HIGH', '<script>private-code</script>'
                FROM review_cycles WHERE head_sha = ?
                """, HEAD);
        jdbc.update("""
                INSERT INTO findings (id, review_cycle_id, installation_id, repository_id, reviewed_sha, source_provider,
                    source_kind, source_id, body_ref)
                SELECT gen_random_uuid(), id, 101, 1001, head_sha, 'private-provider',
                    'ISSUE_COMMENT', 'private-id', 'private-body'
                FROM review_cycles WHERE head_sha <> ?
                """, HEAD);
        jdbc.update("""
                INSERT INTO provider_budget_denials (invocation_id, ordinal, budget_day, reason, installation_id,
                    repository_id, pr_number, head_sha, denied_at)
                SELECT gen_random_uuid(), 1, (now() AT TIME ZONE 'UTC')::date,
                    CASE WHEN installation_id = 101 AND repository_id = 1001 THEN 'PR_LIMIT' ELSE 'GLOBAL_LIMIT' END,
                    installation_id, repository_id, pr_number, head_sha, now() FROM pr_review_states
                """);
        jdbc.update("""
                INSERT INTO review_requests (id, request_key, installation_id, repository_id, pr_number, head_sha,
                    stage, provider, actor_id, iteration, head_epoch)
                SELECT gen_random_uuid(), '101/1001/38/' || ? || '/BASELINE/codex' || CASE WHEN n = 0 THEN '' ELSE '/' || n END,
                    101, 1001, 38, ?, 'BASELINE', 'codex', 17, n + 1, n FROM generate_series(0, 1) n
                """, HEAD, HEAD);
        attempt(101, 1001, 38, 7, false, 0);
        attempt(101, 1001, 38, 20, true, 0);
        attempt(101, 1001, 39, 100, false, 0);
        attempt(101, 1001, 38, 9000, false, 1);
        attempt(101, 1002, 38, 9000, false, 0);
        attempt(202, 1001, 38, 9000, false, 0);

        var result = get("", AUTH);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(result.headers().firstValue("Content-Security-Policy").orElseThrow())
                .contains("default-src 'none'", "frame-ancestors 'none'");
        assertThat(result.body()).contains(HEAD, "ACTION_REQUIRED", "CI · FAILED", "Requests on SHA <b>2",
                "1 inline · 1 general · 2 pending", "REVIEW_THREAD · HIGH · OPEN", "ISSUE_COMMENT · UNKNOWN · OPEN",
                "PR_LIMIT", "0.000107", "0.000127", "0.000007", "0.000027", "Tokens charged<b>127",
                "Unsettled attempts<b>1")
                .doesNotContain(OTHER, "GLOBAL_LIMIT", "private-", "<script", TOKEN, AUTH, DIGEST);
        jdbc.update("""
                UPDATE pr_review_states SET head_sha = repeat('c',64), state = 'WAITING_FOR_REVIEW', ci_status = 'UNKNOWN'
                WHERE installation_id = 101 AND repository_id = 1001
                """);
        assertThat(get("", AUTH).body()).contains("c".repeat(64), "WAITING_FOR_REVIEW", "CI · UNKNOWN",
                "Requests on SHA <b>0", "0.000027", "2 pending").doesNotContain("ACTION_REQUIRED", "CI · FAILED");
    }

    @Test
    void reportsAnAccountingHoldRaisedElsewhereWithoutItsSource() throws Exception {
        assertThat(get("", AUTH).body()).contains("No alerts for this repository.");
        attempt(202, 1001, 38, 9000, false, 0);
        overage(202);
        assertThat(get("", AUTH).body()).contains("ACCOUNTING_HOLD", "DATABASE_WIDE", "Alerts <span class=\"count\">1<")
                .doesNotContain("VERIFIED_BOUND_EXCEEDED", OTHER, ">202<", "Installation 202", "b".repeat(40));
        attempt(101, 1001, 38, 7, false, 0);
        overage(101);
        assertThat(get("", AUTH).body()).contains("VERIFIED_BOUND_EXCEEDED", "Alerts <span class=\"count\">1<")
                .doesNotContain("DATABASE_WIDE");
    }

    private enum HoldSource { LOCAL, EXTERNAL, BOTH }

    @ParameterizedTest
    @CsvSource({"9, LOCAL", "10, LOCAL", "9, EXTERNAL", "10, EXTERNAL", "9, BOTH", "10, BOTH"})
    void prioritizesAccountingHoldsOverNewerDeadLetters(int newer, HoldSource source) throws Exception {
        jdbc.update("""
                INSERT INTO inbox_events (id, delivery_id, event_type, installation_id, repository_id,
                    pr_number, payload_sha256, correlation_id, verified_at, received_at, status, processed_at)
                SELECT gen_random_uuid(), gen_random_uuid()::text, 'pull_request', 101, 1001,
                    500 + n, repeat('a',64), gen_random_uuid(), now() - interval '1 hour',
                    now() - interval '1 hour', 'DEAD', now() - n * interval '1 minute'
                FROM generate_series(1, ?) n
                """, newer);

        if (source != HoldSource.LOCAL) {
            // Multiple external reports must reveal only one database-wide warning.
            jdbc.update("""
                    INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                    VALUES (202, 1002, true)
                    """);
            attempt(202, 1002, 777, 9000, false, 0);
            attempt(202, 1002, 778, 9000, false, 0);
            overage(202);
        }
        if (source != HoldSource.EXTERNAL) {
            attempt(101, 1001, 38, 7, false, 0);
            overage(101);
        }

        String body = get("", AUTH).body();
        assertThat(body).contains("Alerts <span class=\"count\">" + (newer + 1) + "<")
                .containsOnlyOnce("ACCOUNTING_HOLD")
                .containsSubsequence("ACCOUNTING_HOLD", "POISON_EVENT", "#501", "#509")
                .doesNotContain("#510", ">202<", ">1002<", "#777", "#778");
        assertThat(countOccurrencesOf(body, "<div class=\"alert\">")).isEqualTo(10);
        if (source == HoldSource.EXTERNAL) {
            assertThat(body).containsOnlyOnce("DATABASE_WIDE").contains("Time unknown")
                    .doesNotContain("VERIFIED_BOUND_EXCEEDED", "b".repeat(40), "01 Jan 2025");
        } else {
            assertThat(body).contains("VERIFIED_BOUND_EXCEEDED", "01 Jan 2025").doesNotContain("DATABASE_WIDE");
        }
        if (newer == 10) assertThat(body).contains("Showing 10 · Active holds first");

        jdbc.update("""
                UPDATE provider_budget_policy SET cleared_through_report = (SELECT max(report_sequence) FROM provider_usage_reports)
                """);
        String cleared = get("", AUTH).body();
        assertThat(cleared).doesNotContain("ACCOUNTING_HOLD", "DATABASE_WIDE", "Active holds first")
                .contains("Alerts <span class=\"count\">" + newer + "<")
                .containsSubsequence("#501", "#502", "#" + (500 + newer));
        assertThat(countOccurrencesOf(cleared, "POISON_EVENT")).isEqualTo(newer);
    }

    private void overage(long installation) {
        jdbc.update("""
                INSERT INTO provider_usage_reports (invocation_id, ordinal, report_id, recorded_at, outcome, reason,
                    input_tokens, output_tokens, usd_micros, exceeds_bound)
                SELECT invocation_id, ordinal, gen_random_uuid(), '2025-01-01 00:00:00+00', 'SUCCEEDED', 'COMPLETED',
                    input_tokens, output_tokens, usd_micros, true
                FROM provider_usage_attempts WHERE installation_id = ?
                """, installation);
    }

    @Test
    void formatsNumbersIndependentlyOfTheServerLocale() throws Exception {
        attempt(101, 1001, 38, 127000, false, 0);
        var original = Locale.getDefault();
        try {
            for (String tag : new String[]{"de-DE", "ar-EG"}) {
                Locale.setDefault(Locale.forLanguageTag(tag));
                assertThat(get("", AUTH).body()).contains("Tokens charged<b>127,000<", "Repository 1001<", "#38<");
            }
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void intersectsActorGrantsDeploymentAndLiveMembershipBeforeRenderingNavigation() throws Exception {
        grant(101, 1003); // outside deployment
        assertThat(get("", AUTH).body()).doesNotContain(">1003<", ">202<", ">1002<", OTHER);
        deny("?installation=101&repository=1002", AUTH);
        deny("?installation=101&repository=1003", AUTH);
        deny("?installation=202&repository=1001", AUTH);
        grant(202, 1001);
        grant(101, 1002);
        assertThat(get("?installation=202", AUTH).body()).contains(OTHER, "Installation 202").doesNotContain(HEAD);
        assertThat(get("?installation=101&repository=1002", AUTH).body()).contains(OTHER).doesNotContain(HEAD);
        deny("?installation=202&repository=1002", AUTH);
        jdbc.update("UPDATE installation_repositories SET enabled = false WHERE repository_id = 1002");
        jdbc.update("UPDATE installations SET status = 'SUSPENDED' WHERE installation_id = 202");
        deny("?installation=101&repository=1002", AUTH);
        deny("?installation=202", AUTH);
        assertThat(get("", AUTH).body()).contains(HEAD).doesNotContain(">1002<", ">202<");
    }

    @Test
    void requiresCurrentViewerCredentialOnEveryRequest() throws Exception {
        deny("", null);
        deny("", "Basic !!!");
        deny("", "Bearer " + TOKEN);
        deny("", basic("17:" + "f".repeat(64)));
        deny("", basic("18:" + TOKEN));
        assertThat(get("", AUTH).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE dashboard_viewer_grants SET revoked_at = now()");
        deny("", AUTH);
        jdbc.update("""
                UPDATE dashboard_viewer_grants SET revoked_at = NULL, issued_at = now() - interval '5 minutes',
                    expires_at = now() - interval '1 minute'
                """);
        deny("", AUTH);
        jdbc.update("""
                UPDATE dashboard_viewer_grants SET issued_at = now() + interval '1 minute',
                    expires_at = now() + interval '5 minutes'
                """);
        deny("", AUTH);
    }

    @Test
    void deniesSnapshotIfViewerGrantExpiresWhileReadingLedger() throws Exception {
        try (var holder = Objects.requireNonNull(jdbc.getDataSource()).getConnection();
                var statement = holder.createStatement()) {
            holder.setAutoCommit(false);
            statement.execute("LOCK TABLE provider_usage_attempts IN ACCESS EXCLUSIVE MODE");
            int blocker;
            try (var row = statement.executeQuery("SELECT pg_backend_pid()")) {
                row.next();
                blocker = row.getInt(1);
            }
            jdbc.update("UPDATE dashboard_viewer_grants SET expires_at = clock_timestamp() + interval '2 seconds'");
            var response = CLIENT.sendAsync(request("", AUTH), HttpResponse.BodyHandlers.ofString());
            try {
                awaitBlockedQuery(blocker, "%operator_provider_usage%");
                jdbc.query("""
                        SELECT pg_sleep(greatest(0, extract(epoch FROM expires_at - clock_timestamp()))::double precision)
                        FROM dashboard_viewer_grants
                        """, rs -> {});
            } finally {
                holder.rollback();
            }
            var denied = response.get(5, TimeUnit.SECONDS);
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(denied.body()).isEmpty();
        }
    }

    @Test
    void keepsStateAndUsageOnOneSnapshotDuringConcurrentChanges() throws Exception {
        attempt(101, 1001, 38, 7, false, 0);
        try (var holder = Objects.requireNonNull(jdbc.getDataSource()).getConnection();
                var statement = holder.createStatement()) {
            holder.setAutoCommit(false);
            statement.execute("LOCK TABLE pr_review_states IN ACCESS EXCLUSIVE MODE");
            int blocker;
            try (var row = statement.executeQuery("SELECT pg_backend_pid()")) {
                row.next();
                blocker = row.getInt(1);
            }
            var response = CLIENT.sendAsync(request("", AUTH), HttpResponse.BodyHandlers.ofString());
            try {
                awaitBlockedQuery(blocker, "%SELECT s.pr_number, s.head_sha, s.state%");
                statement.executeUpdate("""
                        UPDATE pr_review_states SET head_sha = repeat('c',64), state = 'WAITING_FOR_REVIEW'
                        WHERE installation_id = 101 AND repository_id = 1001
                        """);
                statement.executeUpdate("""
                        UPDATE provider_usage_attempts SET charged_usd_micros = 5, usd_micros = 5
                        """);
                holder.commit();
            } finally {
                holder.rollback();
            }
            assertThat(response.get(5, TimeUnit.SECONDS).body()).contains(HEAD, "ACTION_REQUIRED", "0.000007")
                    .doesNotContain("0.000005", "c".repeat(64));
            assertThat(get("", AUTH).body()).contains("c".repeat(64), "WAITING_FOR_REVIEW", "0.000005")
                    .doesNotContain("0.000007", HEAD);
        }
    }

    private void awaitBlockedQuery(int blocker, String query) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)) AND query LIKE ?)
                    """, Boolean.class, blocker, query))) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Dashboard did not reach the expected lock wait");
    }

    @Test
    void unavailableLedgerReturnsNoPartialResponseOrDatabaseDiagnostics() throws Exception {
        jdbc.execute("ALTER VIEW operator_provider_usage RENAME TO unavailable_usage");
        try {
            var result = get("", AUTH);
            assertThat(result.statusCode()).isEqualTo(503);
            assertThat(result.body()).isEmpty();
        } finally {
            jdbc.execute("ALTER VIEW unavailable_usage RENAME TO operator_provider_usage");
        }
    }

    @Test
    void rejectsAmbiguousFiltersAndBoundsPages() throws Exception {
        for (String query : new String[]{"?repository=1001", "?installation=101&installation=202", "?installation=-1",
                "?token=secret", "?installation=101&repository=1001&before=2147483648"}) {
            assertThat(get(query, AUTH).statusCode()).isEqualTo(400);
        }
        jdbc.update("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha)
                SELECT 101, 1001, n, repeat('f',40) FROM generate_series(39,48) n
                """);
        assertThat(get("", AUTH).body()).contains("#48", "before=39").doesNotContain(HEAD);
        assertThat(get("?installation=101&repository=1001&before=39", AUTH).body())
                .contains(HEAD, "First page", "Measured USD <b>—").doesNotContain("#39", OTHER);
    }

    private void attempt(long installation, long repository, int pr, long micros, boolean pending, int daysAgo) {
        jdbc.update("""
                INSERT INTO provider_usage_attempts (invocation_id, ordinal, installation_id, repository_id, pr_number,
                    head_sha, provider, model, billing_account, pricing_effective_date, admitted_at, budget_day,
                    max_tokens, max_usd_micros, outcome, input_tokens, output_tokens, usd_micros,
                    charged_tokens, charged_usd_micros)
                VALUES (gen_random_uuid(), 1, ?, ?, ?, repeat('b',40), 'fixture', 'private-model', 'private-account',
                    current_date, now() - ? * interval '24 hours', (now() AT TIME ZONE 'UTC')::date - ?,
                    ?, ?, ?, ?, ?, ?, ?, ?)
                """, installation, repository, pr, daysAgo, daysAgo, micros, micros, pending ? "UNKNOWN" : "SUCCEEDED",
                pending ? null : micros, pending ? null : 0, pending ? null : micros, micros, micros);
    }

    private void grant(long installation, long repository) {
        jdbc.update("""
                INSERT INTO dashboard_viewer_grants (actor_id, token_sha256, installation_id, repository_id, expires_at)
                VALUES (17, ?, ?, ?, now() + interval '10 minutes')
                """, DIGEST, installation, repository);
    }

    private static String basic(String credentials) {
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.US_ASCII));
    }

    private void deny(String query, String auth) throws Exception {
        var result = get(query, auth);
        assertThat(result.statusCode()).isEqualTo(401);
        assertThat(result.body()).isEmpty();
    }

    private HttpResponse<String> get(String query, String auth) throws Exception {
        return CLIENT.send(request(query, auth), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String query, String auth) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/operator/dashboard/" + query))
                .timeout(Duration.ofSeconds(10)).GET();
        if (auth != null) request.header("Authorization", auth);
        return request.build();
    }
}
