package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import io.github.stevdrey.prrevieworchestrator.PrReviewOrchestratorApplication;
import io.github.stevdrey.prrevieworchestrator.application.IngestReviewEvidence;
import io.github.stevdrey.prrevieworchestrator.application.ReviewLifecycle;
import io.github.stevdrey.prrevieworchestrator.domain.*;
import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.*;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewTransition.Action;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore;
import io.github.stevdrey.prrevieworchestrator.ports.PullRequestHead;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@DirtiesContext
@SpringBootTest(classes = PrReviewOrchestratorApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OwnerControlsIntegrationTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String HEAD = "a".repeat(40);
    private static final String NEXT = "b".repeat(64);
    private static final String TOKEN = "c".repeat(64);
    private static final String VIEWER = "d".repeat(64);
    private static final String PATH = "/operator/owner/101/1001/39";
    private static final PullRequestId PR = new PullRequestId(new RepositoryScope(101, 1001), 39);
    private static final ReviewTransition.Gates ELIGIBLE =
            new ReviewTransition.Gates(true, false, false, true, false, ReviewTransition.Ci.UNKNOWN);

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse(System.getProperty("test.postgres.image")).asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("orchestrator.github.repositories.101[0]", () -> "1001");
        registry.add("orchestrator.github.repositories.202[0]", () -> "1001");
        registry.add("orchestrator.dashboard.enabled", () -> "true");
        registry.add("orchestrator.owner.enabled", () -> "true");
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReviewLifecycle lifecycle;
    @Autowired IngestReviewEvidence evidence;
    @Autowired OwnerControlStore owners;
    @MockitoBean PullRequestHead heads;

    @AfterAll
    static void close() { CLIENT.close(); }

    @BeforeEach
    void setup() {
        jdbc.execute("TRUNCATE installations CASCADE");
        jdbc.update("INSERT INTO installations (installation_id, account_id) VALUES (101, 1), (202, 2)");
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (101, 1001, true), (101, 1002, true), (202, 1001, true)
                """);
        jdbc.update("""
                INSERT INTO pr_review_states (installation_id, repository_id, pr_number, head_sha, state)
                VALUES (101, 1001, 39, ?, 'REVIEWING'), (202, 1001, 39, ?, 'NEW'), (101, 1002, 39, ?, 'NEW')
                """, HEAD, NEXT, NEXT);
        grant(TOKEN);
        jdbc.update("""
                INSERT INTO dashboard_viewer_grants (actor_id, token_sha256, installation_id, repository_id, expires_at)
                VALUES (17, ?, 101, 1001, now() + interval '10 minutes')
                """, digest(VIEWER));
        when(heads.current(PR)).thenReturn(new Head(PR, HEAD, true, false));
    }

    @Test
    void requiresIndependentOwnerIdentityAndActiveAllowlistedScopeOnEveryRequest() throws Exception {
        assertThat(send(PATH, null, null).statusCode()).isEqualTo(401);
        assertThat(send(PATH, "17:" + VIEWER, null).statusCode()).isEqualTo(401);
        assertThat(send(PATH, "18:" + TOKEN, null).statusCode()).isEqualTo(401);
        assertThat(send("/operator/owner/202/1001/39", "17:" + TOKEN, null).statusCode()).isEqualTo(401);
        var viewer = send("/operator/dashboard/", "17:" + VIEWER, null);
        assertThat(viewer.body()).contains(PATH, "Read only").doesNotContain("<form");
        var owner = send(PATH, "17:" + TOKEN, null);
        assertThat(owner.headers().firstValue("Content-Security-Policy")).hasValueSatisfying(
                value -> assertThat(value).contains("form-action 'self'", "default-src 'none'", "frame-ancestors 'none'"));
        assertThat(owner.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(owner.body()).contains(HEAD, "PR review").doesNotContain(TOKEN, digest(TOKEN), NEXT);
        String pause = form(owner.body(), "PAUSE");
        assertThat(send(PATH, "17:" + VIEWER, pause).statusCode()).isEqualTo(403);
        jdbc.update("UPDATE installation_repositories SET enabled = false WHERE repository_id = 1001");
        assertThat(post(pause).statusCode()).isEqualTo(401);
        jdbc.update("UPDATE installation_repositories SET enabled = true");
        jdbc.update("UPDATE owner_grants SET repository_id = 1002");
        assertThat(send("/operator/owner/101/1002/39", "17:" + TOKEN, null).statusCode()).isEqualTo(401);
        jdbc.update("UPDATE owner_grants SET repository_id = 1001, revoked_at = now()");
        assertThat(post(pause).statusCode()).isEqualTo(401);
        jdbc.update("UPDATE owner_grants SET revoked_at = NULL, issued_at = now() - interval '2 minutes', expires_at = now()");
        assertThat(post(pause).statusCode()).isEqualTo(401);
        assertThat(count("owner_actions")).isZero();
    }

    @Test
    void deniesCsrfBlankReasonsMergeRequestsAndInjectedOverrides() throws Exception {
        var pause = form(page(), "PAUSE");
        assertThat(post(pause.replace("PAUSE", "MERGE")).statusCode()).isEqualTo(403);
        assertThat(post(pause.replace(HEAD, NEXT)).statusCode()).isEqualTo(403);
        assertThat(post(pause.replace("csrf=", "csrf=bad")).statusCode()).isEqualTo(403);
        assertThat(send(PATH + "?actor=1", "17:" + TOKEN, pause).statusCode()).isEqualTo(400);
        for (String bad : List.of("&reason=duplicate", "&actor=17", "&merge=true", "&ci=PASSED", "&action=APPROVE")) {
            assertThat(post(pause + bad).statusCode()).isEqualTo(400);
        }
        for (String bad : List.of("", "+%20", "a%00b", "a%0Ab", "a".repeat(241))) {
            assertThat(post(pause.replace("triage", bad)).statusCode()).isEqualTo(400);
        }
        assertThat(count("owner_actions")).isZero();
        assertThat(current().state()).isEqualTo(PullRequestReview.State.REVIEWING);
        verifyNoInteractions(heads);
    }

    @Test
    void concurrentPauseRetryAndSingleUseResumeHaveOneEffectAndEscapedAttribution() throws Exception {
        var pause = form(page(), "PAUSE").replace("triage", encode("Review <script>x</script> & confirm"));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> post(pause));
            var second = workers.submit(() -> post(pause));
            assertThat(first.get().statusCode()).isEqualTo(303);
            assertThat(second.get().statusCode()).isEqualTo(303);
        }
        assertThat(post(pause + "different").statusCode()).isEqualTo(409);
        assertThat(current().state()).isEqualTo(PullRequestReview.State.PAUSED);
        assertThat(count("owner_actions")).isOne();
        assertThat(page()).contains("Owner 17", "&lt;script&gt;x&lt;/script&gt;", "APPLIED", HEAD)
                .doesNotContain("<script>", "Resume PR");
        assertThat(send("/operator/dashboard/", "17:" + VIEWER, null).body()).doesNotContain("&lt;script&gt;");
        assertThat(post(form(page(), "APPROVE_RESUME")).statusCode()).isEqualTo(303);
        assertThat(jdbc.queryForObject("""
                SELECT approval_until <= occurred_at + interval '5 minutes' AND approval_until <= expires_at
                FROM owner_actions JOIN owner_grants ON grant_id = id WHERE action = 'APPROVE_RESUME'
                """, Boolean.class)).isTrue();
        grant("e".repeat(64));
        assertThat(send(PATH, "17:" + "e".repeat(64), null).body()).doesNotContain("Resume PR");
        var resume = form(page(), "RESUME");
        assertThat(post(resume).statusCode()).isEqualTo(303);
        assertThat(post(resume).statusCode()).isEqualTo(303);
        assertThat(current().state()).isEqualTo(PullRequestReview.State.REVIEWING);
        assertThat(current().version()).isEqualTo(2);
        assertThat(count("pr_review_transitions")).isEqualTo(2);
        assertThat(count("owner_actions")).isEqualTo(3);
        assertThat(count("review_requests")).isZero();
        verify(heads, times(2)).current(PR);
    }

    @Test
    void revokedExpiredAndSupersededApprovalsCannotResume() throws Exception {
        pauseAndApprove();
        var approved = page();
        assertThat(post(form(approved, "CANCEL_APPROVAL")).statusCode()).isEqualTo(303);
        assertThat(post(form(approved, "RESUME")).statusCode()).isEqualTo(409);
        assertThat(post(form(page(), "APPROVE_RESUME")).statusCode()).isEqualTo(303);
        var expired = form(page(), "RESUME");
        jdbc.update("""
                UPDATE owner_actions SET occurred_at = now() - interval '6 minutes', approval_until = now() - interval '1 minute'
                WHERE approval_until IS NOT NULL
                """);
        assertThat(post(expired).body()).contains("STALE_TARGET");
        assertThat(post(form(page(), "APPROVE_RESUME")).statusCode()).isEqualTo(303);
        String stale = form(page(), "RESUME");
        step(Action.CONFIRM_HEAD);
        assertThat(post(stale).body()).contains("STALE_VERSION");
        assertThat(current().state()).isEqualTo(PullRequestReview.State.PAUSED);
        assertThat(page()).doesNotContain("Resume PR");
    }

    @Test
    void rejectsStaleAndUnavailableRemoteEvidenceAndRechecksAuthorityAfterReading() throws Exception {
        var old = form(page(), "STOP_REVIEWS");
        assertThat(post(form(page(), "PAUSE")).statusCode()).isEqualTo(303);
        assertThat(post(old).body()).contains("STALE_VERSION");
        when(heads.current(PR)).thenReturn(new Head(PR, HEAD, false, false), new Head(PR, HEAD, true, true),
                new Head(PR, NEXT, true, false)).thenThrow(new IllegalStateException("private-fixture"))
                .thenAnswer(call -> {
                    jdbc.update("UPDATE owner_grants SET revoked_at = now()");
                    return new Head(PR, HEAD, true, false);
                });
        for (String reason : List.of("GUARD_REJECTED", "GUARD_REJECTED", "STALE_HEAD", "HEAD_UNAVAILABLE")) {
            var result = post(form(page(), "APPROVE_RESUME"));
            assertThat(result.body()).contains(reason).doesNotContain("private-fixture");
            assertThat(page()).contains(reason).doesNotContain("Resume PR");
        }
        assertThat(post(form(page(), "APPROVE_RESUME")).statusCode()).isEqualTo(401);
        assertThat(current().state()).isEqualTo(PullRequestReview.State.PAUSED);
    }

    @Test
    void aPushDuringTheRemoteReadPreventsCommitEvenWhenGithubReturnsTheOldHead() throws Exception {
        pauseAndApprove();
        var resume = form(page(), "RESUME");
        when(heads.current(PR)).thenAnswer(call -> {
            step(Action.UPDATE_HEAD);
            return new Head(PR, HEAD, true, false);
        });
        assertThat(post(resume).body()).contains("STALE_HEAD");
        assertThat(current().headSha()).isEqualTo(NEXT);
        assertThat(current().state()).isEqualTo(PullRequestReview.State.PAUSED);
    }

    @Test
    void failedAuditRollsBackTheTransitionAndLeavesTheRequestRetryable() throws Exception {
        var pause = form(page(), "PAUSE");
        jdbc.execute("ALTER TABLE owner_actions ADD CONSTRAINT reject_fixture CHECK (false)");
        try {
            var result = post(pause);
            assertThat(result.statusCode()).isEqualTo(503);
            assertThat(result.body()).doesNotContain("triage", "reject_fixture");
            assertThat(current().version()).isZero();
            assertThat(count("pr_review_transitions")).isZero();
        } finally {
            jdbc.execute("ALTER TABLE owner_actions DROP CONSTRAINT reject_fixture");
        }
        assertThat(post(pause).statusCode()).isEqualTo(303);
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"ISSUE_COMMENT", "REVIEW", "REVIEW_COMMENT"})
    void manualDispositionIsAuditedAndGatesTheExactFindingWithoutVerifyingAFix(Kind kind) throws Exception {
        var cycle = createCycle();
        observe(cycle, kind, 1);
        var first = page();
        assertThat(first).contains(kind.name(), "OPEN").doesNotContain("private-reviewer", "private-id", "private-path");
        String obsolete = form(first, "DISMISS");
        observe(cycle, kind, 2);
        assertThat(post(obsolete).body()).contains("STALE_TARGET");
        assertThat(post(form(page(), "ACKNOWLEDGE")).statusCode()).isEqualTo(303);
        assertThat(page()).contains("ACKNOWLEDGED").doesNotContain(">Acknowledge<");
        assertThat(assertThrows(ReviewConflict.class, () -> step(Action.BASELINE_CLEAN)).code())
                .isEqualTo(ReviewConflict.Code.GUARD_REJECTED);
        var dismiss = form(page(), "DISMISS");
        assertThat(post(dismiss).statusCode()).isEqualTo(303);
        assertThat(post(dismiss).statusCode()).isEqualTo(303);
        assertThat(page()).contains("DISMISSED").doesNotContain(">Dismiss<");
        assertThat(current().baselineCleanSha()).isNull();
        assertThat(count("owner_actions")).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM findings WHERE verified_at IS NOT NULL OR status = 'VERIFIED_FIXED'
                    OR evidence_sha IS NOT NULL
                """, Integer.class)).isZero();
        if (kind == Kind.REVIEW_COMMENT) {
            assertThat(count("general_feedback_dispositions")).isZero();
            assertThat(jdbc.queryForObject("SELECT thread_resolved FROM findings", Boolean.class)).isTrue();
        } else {
            assertThat(jdbc.queryForList("""
                    SELECT actor || '/' || action FROM general_feedback_dispositions ORDER BY disposition_order
                    """, String.class)).containsExactly("owner:17/ACKNOWLEDGE", "owner:17/DISMISS");
        }
        step(Action.BASELINE_CLEAN);
        assertThat(current().baselineCleanSha()).isEqualTo(HEAD);
        observe(cycle, kind, 2, 3);
        assertThat(current().baselineCleanSha()).isEqualTo(HEAD);
        assertThat(page()).contains("DISMISSED").doesNotContain(">Dismiss<");
        observe(cycle, kind, 3, 4);
        assertThat(current().baselineCleanSha()).isNull();
        assertThat(current().state()).isEqualTo(PullRequestReview.State.ACTION_REQUIRED);
        assertThat(page()).contains("OPEN", ">Dismiss<");
    }

    @Test
    void sameShaConfirmationDoesNotReviveAnInlineDismissalOrApproval() throws Exception {
        observe(createCycle(), Kind.REVIEW_COMMENT, 1);
        assertThat(post(form(page(), "DISMISS")).statusCode()).isEqualTo(303);
        assertThat(page()).contains("DISMISSED");
        step(Action.CONFIRM_HEAD);
        assertThat(page()).contains("OPEN", ">Acknowledge<");
        step(Action.START_REVIEW);
        assertThrows(ReviewConflict.class, () -> step(Action.BASELINE_CLEAN));
    }

    @Test
    void stopAffectsAllPrsInOnePairAndCannotBeUndoneByAnOldForm() throws Exception {
        pauseAndApprove();
        var old = form(page(), "RESUME");
        var stop = form(page(), "STOP_REVIEWS");
        var staleStop = form(page(), "STOP_REVIEWS");
        assertThat(post(stop).statusCode()).isEqualTo(303);
        String stopped = page();
        assertThat(stopped).contains("Release emergency stop").doesNotContain("Resume PR", "Approve resume");
        lifecycle.create(new PullRequestId(PR.scope(), 40), HEAD);
        var second = send("/operator/owner/101/1001/40", "17:" + TOKEN, null);
        assertThat(second.body()).contains("Release emergency stop", "STOP_REVIEWS");
        var staleRelease = form(stopped, "RESTORE_REVIEWS");
        var release = form(page(), "RESTORE_REVIEWS");
        assertThat(post(release).statusCode()).isEqualTo(303);
        assertThat(post(old).body()).contains("STALE_TARGET");
        assertThat(post(staleStop).body()).contains("STALE_TARGET");
        assertThat(post(form(page(), "STOP_REVIEWS")).statusCode()).isEqualTo(303);
        assertThat(post(release).statusCode()).isEqualTo(303); // Original receipt, no new effect.
        assertThat(post(staleRelease).body()).contains("STALE_TARGET");
        assertThat(page()).contains("Release emergency stop");
    }

    @Test
    void releaseNeedsNoGithubReadOrOpenPullRequest() throws Exception {
        when(heads.current(PR)).thenThrow(new IllegalStateException("offline"));
        assertThat(post(form(page(), "STOP_REVIEWS")).statusCode()).isEqualTo(303);
        assertThat(post(form(page(), "RESTORE_REVIEWS")).statusCode()).isEqualTo(303);
        assertThat(page()).contains("Stop repository reviews");

        doReturn(new Head(PR, HEAD, false, false)).when(heads).current(PR);
        assertThat(post(form(page(), "STOP_REVIEWS")).statusCode()).isEqualTo(303);
        assertThat(post(form(page(), "RESTORE_REVIEWS")).statusCode()).isEqualTo(303);

        assertThat(post(form(page(), "STOP_REVIEWS")).statusCode()).isEqualTo(303);
        var login = new OwnerControlStore.Login(17, digest(TOKEN));
        var disconnected = new OwnerPage(new OwnerForm(login, PR), PATH, owners.read(login, PR, null), false)
                .render(17, "nonce", "");
        assertThat(disconnected).contains("GitHub head checks unavailable", "Release emergency stop");
        assertThat(post(form(disconnected, "RESTORE_REVIEWS")).statusCode()).isEqualTo(303);
    }

    private UUID createCycle() {
        var cycle = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO review_cycles (id, installation_id, repository_id, pr_number, head_sha, stage, review_provider)
                VALUES (?, 101, 1001, 39, ?, 'BASELINE', 'github')
                """, cycle, HEAD);
        return cycle;
    }

    private void observe(UUID cycle, Kind kind, int revision) { observe(cycle, kind, revision, revision); }

    private void observe(UUID cycle, Kind kind, int revision, int read) {
        var time = Instant.parse("2026-12-01T00:00:00Z").plusSeconds(revision);
        String hash = digest("body-" + revision);
        boolean review = kind == Kind.REVIEW;
        var source = kind == Kind.REVIEW_COMMENT
                ? new Source("private-id", kind, "review", "thread", null, "private-reviewer", HEAD, HEAD,
                        hash, time, null, true, false, "private-path", 2, 1, Severity.HIGH)
                : new Source("private-id", kind, review ? "private-id" : null, null, null, "private-reviewer",
                        review ? HEAD : null, null, hash, time, review ? "COMMENTED" : null,
                        null, null, null, null, null, Severity.UNKNOWN, Feedback.NEEDS_HUMAN);
        assertThat(evidence.ingest(new Snapshot(UUID.randomUUID(), cycle, PR, "github", HEAD,
                Instant.parse("2026-12-01T00:00:00Z").plusSeconds(read), List.of(source)))).isTrue();
    }

    private void pauseAndApprove() throws Exception {
        assertThat(post(form(page(), "PAUSE")).statusCode()).isEqualTo(303);
        assertThat(post(form(page(), "APPROVE_RESUME")).statusCode()).isEqualTo(303);
    }

    private PullRequestReview current() { return lifecycle.find(PR).orElseThrow(); }

    private void step(Action action) {
        var current = current();
        lifecycle.apply(PR, new ReviewTransition(UUID.randomUUID(), current.version(), current.headSha(), action,
                action == Action.UPDATE_HEAD ? NEXT : null, ELIGIBLE));
    }

    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }

    private void grant(String token) {
        jdbc.update("""
                INSERT INTO owner_grants (actor_id, token_sha256, installation_id, repository_id, expires_at)
                VALUES (17, ?, 101, 1001, now() + interval '10 minutes')
                """, digest(token));
    }

    private String digest(String token) { return Sha256.hex(token.getBytes(StandardCharsets.US_ASCII)); }

    private String form(String page, String action) {
        var match = Pattern.compile("name=\"intent\" value=\"(" + action + ":[^\"]+)\"[^>]*>\\s*"
                + "<input type=\"hidden\" name=\"csrf\" value=\"([a-f0-9]+)\"").matcher(page);
        assertThat(match.find()).as("form for %s", action).isTrue();
        return "intent=" + encode(match.group(1)) + "&csrf=" + match.group(2) + "&reason=triage";
    }

    private String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private String page() throws Exception {
        var result = send(PATH, "17:" + TOKEN, null);
        assertThat(result.statusCode()).isEqualTo(200);
        return result.body();
    }

    private HttpResponse<String> post(String body) throws Exception { return send(PATH, "17:" + TOKEN, body); }

    private HttpResponse<String> send(String path, String credential, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(8));
        if (credential != null) request.header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString(credential.getBytes(StandardCharsets.US_ASCII)));
        if (body != null) request.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
