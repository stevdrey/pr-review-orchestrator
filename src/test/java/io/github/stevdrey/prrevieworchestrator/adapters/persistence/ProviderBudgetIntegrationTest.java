package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.application.MeteredProviderCalls;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.*;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Failure.Code.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ProviderBudgetIntegrationTest {
    private static final RepositoryScope FIRST = new RepositoryScope(101, 1001);
    private static final RepositoryScope OTHER_REPO = new RepositoryScope(101, 1002);
    private static final RepositoryScope OTHER_INSTALLATION = new RepositoryScope(202, 2002);
    private static final RepositoryScope REINSTALLED = new RepositoryScope(202, 1001);
    private static final String SHA = "a".repeat(40);

    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            Objects.requireNonNull(System.getProperty("test.postgres.image"))).asCompatibleSubstituteFor("postgres"));

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        jdbc.execute("TRUNCATE installations CASCADE");
        jdbc.update("""
                INSERT INTO installations (installation_id, account_id) VALUES (101, 1), (202, 2)
                """);
        jdbc.update("""
                INSERT INTO installation_repositories (installation_id, repository_id, enabled)
                VALUES (101, 1001, true), (101, 1002, true), (202, 2002, true), (202, 1001, true)
                """);
        jdbc.update("DELETE FROM provider_budget_policy");
        jdbc.update("INSERT INTO provider_budget_policy DEFAULT VALUES");
    }

    @Test void startsDisabledAndChecksRepositoryAuthorizationBeforeAdmission() {
        var attempt = attempt(FIRST, 1, "model-a", 1, 1);
        var calls = new MeteredProviderCalls(budget());
        denies(GLOBAL_LIMIT, () -> calls.dispatch(attempt, () -> fail("Denied call reached provider")));
        denies(GLOBAL_LIMIT, () -> calls.dispatch(attempt, () -> fail("Repeated denial reached provider")));
        limits(100, 100, 100, 100, 100);
        jdbc.update("UPDATE installation_repositories SET enabled = false WHERE installation_id = 101 AND repository_id = 1001");
        assertThrows(AuthorizationDenied.class, () -> calls.dispatch(attempt, () -> fail("Revoked call reached provider")));
        assertEquals(0, count("provider_usage_attempts"));
        assertEquals(1, count("provider_budget_denials"));
        assertEquals("GLOBAL_LIMIT", jdbc.queryForObject("""
                SELECT reason FROM operator_review_alerts WHERE alert = 'BUDGET_EXHAUSTED' AND head_sha = ?
                """, String.class, SHA));
    }

    @Test void operatorUsageSeparatesSettledCostFromRetainedHoldsAndProjectsSafeReasons() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var measured = attempt(FIRST, 7, "model-a", 20, 20);
        var uncertain = attempt(FIRST, 7, "model-a", 20, 20);
        assertTrue(budget.reserveForDispatch(measured));
        assertTrue(budget.reserveForDispatch(uncertain));
        budget.reconcile(measured, report(Outcome.FAILED, Reason.RATE_LIMIT, 3L, 2L, 7L));
        budget.reconcile(uncertain, report(Outcome.UNKNOWN, Reason.TIMEOUT, 1L, null, 2L));

        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM operator_provider_usage WHERE provider = 'one' AND model = 'model-a' AND pr_number = 7
                    AND attempts = 2 AND unresolved_attempts = 1 AND measured_attempts = 1
                    AND measured_usd_micros = 7 AND charged_usd_micros = 27
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM operator_provider_reports WHERE invocation_id = ? AND head_sha = ? AND reason = 'TIMEOUT'
                    AND row_to_json(operator_provider_reports)::text NOT LIKE '%billing-account%'
                """, Integer.class, uncertain.invocationId(), SHA));
    }

    @Test void observerCanInspectConflictingUsageWithoutLedgerAccess() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 7, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 10L, 20L));
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt,
                report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 12L, null, 50L)));

        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            jdbc.execute("CREATE ROLE conflicting_usage_observer_fixture NOLOGIN");
            jdbc.execute("GRANT SELECT ON operator_provider_reports, operator_provider_usage TO conflicting_usage_observer_fixture");
            jdbc.execute("SET LOCAL ROLE conflicting_usage_observer_fixture");
            var observed = jdbc.queryForMap("""
                    SELECT input_tokens, output_tokens, usd_micros, exceeds_bound
                    FROM operator_provider_reports WHERE invocation_id = ? AND reconciliation_conflict
                    """, attempt.invocationId());
            assertEquals(12L, observed.get("input_tokens"));
            assertNull(observed.get("output_tokens"));
            assertEquals(50L, observed.get("usd_micros"));
            assertEquals(true, observed.get("exceeds_bound"));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM operator_provider_usage WHERE pr_number = 7 AND charged_usd_micros = 20
                    """, Integer.class));
            assertFalse(jdbc.queryForObject("""
                    SELECT has_any_column_privilege('provider_usage_reports', 'SELECT')
                        OR has_any_column_privilege('provider_usage_attempts', 'SELECT')
                    """, Boolean.class));
            tx.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @CsvSource({
            "GLOBAL_LIMIT, 10, 35",
            "GLOBAL_LIMIT, 35, 10",
            "PR_LIMIT, 10, 35",
            "PR_LIMIT, 35, 10"
    })
    void concurrentCallsRespectEachBudgetDimensionAcrossInstallations(Failure.Code limit, long tokens, long cost)
            throws Exception {
        boolean samePr = limit == PR_LIMIT;
        long global = samePr ? 1000 : 70;
        limits(global, global, 1000, 1000, samePr ? 70 : 1000);
        var start = new CyclicBarrier(10);
        var decisions = new CountDownLatch(10);
        var release = new CountDownLatch(1);
        var effects = ConcurrentHashMap.<UUID>newKeySet();
        var work = new ArrayList<Future<Boolean>>();
        try (var workers = Executors.newFixedThreadPool(10)) {
            for (int index = 0; index < 10; index++) {
                var scope = index % 2 == 0 ? FIRST : (samePr ? REINSTALLED : OTHER_INSTALLATION);
                var attempt = attempt(scope, samePr ? 7 : index + 1, "model-" + index, tokens, cost);
                work.add(workers.submit(() -> {
                    var calls = new MeteredProviderCalls(budget());
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        return calls.dispatch(attempt, () -> {
                            assertTrue(effects.add(attempt.invocationId()));
                            decisions.countDown();
                            try {
                                assertTrue(release.await(20, TimeUnit.SECONDS), "Timed out awaiting settlement");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                            return report(Outcome.SUCCEEDED, Reason.COMPLETED, 4L, tokens - 4, cost);
                        }).isPresent();
                    } catch (Failure failure) {
                        assertEquals(limit, failure.code());
                        decisions.countDown();
                        return false;
                    }
                }));
            }
            try {
                assertTrue(decisions.await(15, TimeUnit.SECONDS), "Expected ten admission decisions before settlement");
                assertEquals(2, effects.size());
                assertEquals(effects, Set.copyOf(jdbc.queryForList(
                        "SELECT invocation_id FROM provider_usage_attempts WHERE outcome IS NULL", UUID.class)));
                assertEquals(0, count("provider_usage_reports"));
                assertBudgetRaceTotals(limit, tokens, cost);
            } finally {
                release.countDown();
            }
            int admitted = 0;
            for (var future : work) if (future.get(15, TimeUnit.SECONDS)) admitted++;
            assertEquals(2, admitted);
        }
        assertEquals(2, effects.size());
        assertEquals(2, count("provider_usage_reports"));
        assertBudgetRaceTotals(limit, tokens, cost);
    }

    private void assertBudgetRaceTotals(Failure.Code limit, long tokens, long cost) {
        assertEquals(2, count("provider_usage_attempts"));
        assertEquals(2 * cost, total("charged_usd_micros"));
        assertEquals(2 * tokens, total("charged_tokens"));
        assertEquals(8, jdbc.queryForObject("SELECT count(*) FROM provider_budget_denials WHERE reason = ?",
                Integer.class, limit.name()));
    }

    @Test void concurrentDuplicateAndRollbackOfCallerTransactionCannotRedrive() throws Exception {
        limits(100, 100, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "model-a", 25, 25);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var first = workers.submit(() -> new TransactionTemplate(manager).execute(status -> {
                var result = new MeteredProviderCalls(budget()).dispatch(attempt, () -> {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(failure);
                    }
                    return report(Outcome.SUCCEEDED, Reason.COMPLETED, 2L, 3L, 6L);
                });
                status.setRollbackOnly();
                return result.isPresent();
            }));
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(25L, total("charged_tokens"));
                denies(OUTCOME_UNKNOWN, () -> new MeteredProviderCalls(budget())
                        .dispatch(attempt, () -> fail("Duplicate reached provider")));
            } finally {
                release.countDown();
            }
            assertTrue(first.get(15, TimeUnit.SECONDS));
        }
        assertEquals(5L, total("charged_tokens"));
        assertEquals(1, count("provider_usage_attempts"));
        assertEquals(1, count("provider_usage_reports"));
    }

    @Test void chargesScopeQuotasIndependentlyAcrossModelsAndReinstallations() {
        limits(100, 100, 30, 20, 10);
        var budget = budget();
        assertTrue(budget.reserveForDispatch(attempt(FIRST, 1, "a", 10, 10)));
        denies(PR_LIMIT, () -> budget.reserveForDispatch(attempt(REINSTALLED, 1, "b", 1, 1)));
        assertTrue(budget.reserveForDispatch(attempt(FIRST, 2, "b", 10, 10)));
        denies(REPOSITORY_LIMIT, () -> budget.reserveForDispatch(attempt(REINSTALLED, 3, "b", 1, 1)));
        assertTrue(budget.reserveForDispatch(attempt(OTHER_REPO, 1, "b", 10, 10)));
        denies(INSTALLATION_LIMIT, () -> budget.reserveForDispatch(attempt(OTHER_REPO, 2, "b", 1, 1)));
        assertTrue(budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "b", 10, 10)));
        assertEquals(40L, total("charged_tokens"));
    }

    @Test void partialUsageHoldsBothDimensionsAndOnlyVerifiedTerminalFailurePermitsRetry() {
        limits(100, 100, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "model-a", 90, 90);
        var retry = retry(attempt);
        var calls = new MeteredProviderCalls(budget());
        var partial = report(Outcome.UNKNOWN, Reason.TIMEOUT, 15L, null, null);
        denies(OUTCOME_UNKNOWN, () -> calls.dispatch(attempt, () -> partial));
        budget().reconcile(attempt, partial);
        assertEquals(90L, total("charged_tokens"));
        assertEquals(90L, total("charged_usd_micros"));
        denies(ATTEMPT_CONFLICT, () -> budget().reserveForDispatch(retry));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt,
                new Report(partial.id(), partial.outcome(), partial.reason(), new Usage(16L, null, null))));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, report(Outcome.NOT_SENT, Reason.GUARD_DENIED, null, null, null)));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, report(Outcome.FAILED, Reason.TIMEOUT, 14L, 1L, 10L)));

        var failed = report(Outcome.FAILED, Reason.TIMEOUT, 15L, 5L, 10L);
        budget().reconcile(attempt, failed);
        budget().reconcile(attempt, failed);
        assertEquals(20L, total("charged_tokens"));
        assertEquals(10L, total("charged_usd_micros"));
        assertTrue(calls.dispatch(retry, () -> report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 25L, 30L)).isPresent());
        assertTrue(calls.dispatch(retry, () -> fail("Settled retry reached provider")).isEmpty());
        assertEquals(55L, total("charged_tokens"));
        assertEquals(40L, total("charged_usd_micros"));
        assertEquals(5, count("provider_usage_reports"));
    }

    @Test void unhandledAdapterErrorIsRedactedAndCrashBeforeReportKeepsTheHold() {
        limits(50, 50, 100, 100, 100);
        var timeout = attempt(FIRST, 1, "a", 20, 20);
        var calls = new MeteredProviderCalls(budget());
        var error = denies(OUTCOME_UNKNOWN, () -> calls.dispatch(timeout, () -> {
            throw new IllegalStateException("private provider payload");
        }));
        assertEquals("OUTCOME_UNKNOWN", error.getMessage());
        assertNull(error.getCause());
        assertEquals("ADAPTER_ERROR", jdbc.queryForObject("SELECT reason FROM provider_usage_reports", String.class));

        var crashed = attempt(FIRST, 2, "b", 30, 30);
        assertTrue(budget().reserveForDispatch(crashed));
        denies(OUTCOME_UNKNOWN, () -> calls.dispatch(crashed, () -> fail("Crashed permit was reissued")));
        denies(GLOBAL_LIMIT, () -> budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "c", 1, 1)));
        jdbc.update("UPDATE installations SET status = 'REVOKED' WHERE installation_id = 101");
        budget().reconcile(crashed, report(Outcome.NOT_SENT, Reason.GUARD_DENIED, null, null, null));
        assertTrue(budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "c", 30, 30)));
    }

    @Test void adapterErrorIsRecordedAsUnknownBeforeItPropagates() {
        limits(50, 50, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "a", 20, 20);
        var calls = new MeteredProviderCalls(budget());
        var error = assertThrows(AssertionError.class, () -> calls.dispatch(attempt, () -> {
            throw new AssertionError("private provider payload");
        }));
        assertEquals("private provider payload", error.getMessage());
        assertEquals("ADAPTER_ERROR", jdbc.queryForObject("SELECT reason FROM provider_usage_reports", String.class));
        assertEquals("UNKNOWN", jdbc.queryForObject("SELECT outcome FROM provider_usage_attempts", String.class));
        assertEquals(20L, total("charged_tokens"));
        assertEquals(20L, total("charged_usd_micros"));
    }

    @Test void failedSettlementPreservesTheOriginalReportForRetryWithoutRedispatch() {
        limits(100, 100, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "model-a", 40, 20);
        var receipt = report(Outcome.SUCCEEDED, Reason.COMPLETED, 15L, 10L, 25L);
        var calls = new MeteredProviderCalls(budget());

        SettlementFailure failure;
        jdbc.execute("ALTER TABLE provider_usage_reports ADD CONSTRAINT test_reject_report CHECK (false)");
        try {
            failure = assertThrows(SettlementFailure.class, () -> calls.dispatch(attempt, () -> receipt));
            assertEquals(OUTCOME_UNKNOWN, failure.code());
            assertEquals(STORE_UNAVAILABLE, failure.settlementCode());
            assertNull(failure.getCause());
            assertEquals(attempt, failure.attempt());
            assertEquals(receipt, failure.report());
            assertEquals(0, count("provider_usage_reports"));
            assertEquals(20L, total("charged_usd_micros"));
        } finally {
            jdbc.execute("ALTER TABLE provider_usage_reports DROP CONSTRAINT test_reject_report");
        }

        denies(OUTCOME_UNKNOWN, () -> calls.dispatch(attempt, () -> fail("Settlement retry reached provider")));
        budget().reconcile(failure.attempt(), failure.report());
        assertTrue(calls.dispatch(attempt, () -> fail("Settled retry reached provider")).isEmpty());
        budget().reconcile(failure.attempt(), failure.report());
        assertEquals(1, count("provider_usage_reports"));
        assertEquals(receipt.id(), jdbc.queryForObject("SELECT report_id FROM provider_usage_reports", UUID.class));
        assertEquals(25L, total("charged_usd_micros"));
        denies(ACCOUNTING_HOLD, () -> budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void outOfOrderPartialReportRecordsOverageWithoutLoweringKnownTokens() {
        limits(100, 100, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget().reserveForDispatch(attempt));
        var newer = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 20L, null, null);
        var older = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 15L, null, 45L);

        budget().reconcile(attempt, newer);
        budget().reconcile(attempt, older);
        budget().reconcile(attempt, older);

        assertEquals(2, count("provider_usage_reports"));
        assertEquals(15L, jdbc.queryForObject("""
                SELECT input_tokens FROM provider_usage_reports WHERE report_id = ? AND exceeds_bound
                """, Long.class, older.id()));
        assertEquals(20L, jdbc.queryForObject("SELECT input_tokens FROM provider_usage_attempts", Long.class));
        assertEquals(40L, total("charged_tokens"));
        assertEquals(45L, total("charged_usd_micros"));
        denies(ACCOUNTING_HOLD, () -> budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));

        var regressive = report(Outcome.SUCCEEDED, Reason.COMPLETED, 15L, 10L, 45L);
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, regressive));
        assertRecordedConflict(regressive, true);
        budget().reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 20L, 10L, 45L));
        assertEquals(30L, total("charged_tokens"));
        assertEquals(45L, total("charged_usd_micros"));

        // A stale partial after settlement is recorded without changing balances; a larger one conflicts.
        budget().reconcile(attempt, report(Outcome.UNKNOWN, Reason.TIMEOUT, 15L, null, null));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, report(Outcome.UNKNOWN, Reason.TIMEOUT, 21L, null, null)));
        assertEquals(6, count("provider_usage_reports"));
        assertEquals(30L, total("charged_tokens"));
        assertEquals(45L, total("charged_usd_micros"));
        assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT outcome FROM provider_usage_attempts", String.class));
    }

    @ParameterizedTest
    @CsvSource(value = {"50, NULL", "NULL, 50", "31, NULL"}, nullValues = "NULL")
    void latePartialOverageAfterSettlementBlocksNewAdmissions(Long input, Long cost) {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 10L, 20L));

        var late = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, input, null, cost);
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, late));

        assertRecordedConflict(late, true);
        assertEquals(Outcome.SUCCEEDED, budget.outcome(attempt).orElseThrow());
        assertEquals(20L, total("charged_tokens"));
        assertEquals(20L, total("charged_usd_micros"));
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void conflictingTerminalReportPreservesOverageEvidence() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 20L, null, null));

        var terminal = report(Outcome.FAILED, Reason.PROVIDER_ERROR, 15L, 5L, 45L);
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, terminal));

        assertRecordedConflict(terminal, true);
        assertEquals(Outcome.UNKNOWN, budget.outcome(attempt).orElseThrow());
        assertEquals(20L, total("input_tokens"));
        assertEquals(40L, total("charged_tokens"));
        assertEquals(40L, total("charged_usd_micros"));
        denies(ATTEMPT_CONFLICT, () -> budget.reserveForDispatch(retry(attempt)));
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void replayingConflictingOverageDoesNotDuplicateAccounting() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 10L, 20L));

        var late = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, null, null, 50L);
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, late));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, late));
        var altered = new Report(late.id(), late.outcome(), late.reason(), new Usage(null, null, 60L));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, altered));

        assertRecordedConflict(late, true);
        assertEquals(2, count("provider_usage_reports"));
        assertEquals(20L, total("charged_usd_micros"));
        assertTrue(new MeteredProviderCalls(budget).dispatch(attempt, () -> fail("Replay reached provider")).isEmpty());
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipleConflictingPartialReportsTriggerCumulativeOverage(boolean reverseOrder) {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 10L, 20L));
        var input = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 25L, null, null);
        var output = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, null, 25L, null);
        var first = reverseOrder ? output : input;
        var second = reverseOrder ? input : output;

        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, first));
        assertRecordedConflict(first, false);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM provider_usage_reports WHERE exceeds_bound", Integer.class));

        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, second));
        assertRecordedConflict(second, true);
        assertEquals(Outcome.SUCCEEDED, budget.outcome(attempt).orElseThrow());
        assertEquals(10L, total("input_tokens"));
        assertEquals(10L, total("output_tokens"));
        assertEquals(20L, total("charged_tokens"));
        assertEquals(20L, total("charged_usd_micros"));
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void conflictingReportWithoutOveragePreservesEvidenceBeforeSettlement() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 20L, null, null));
        var conflict = report(Outcome.FAILED, Reason.PROVIDER_ERROR, 15L, 10L, 20L);

        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, conflict));

        assertRecordedConflict(conflict, false);
        assertEquals(Outcome.UNKNOWN, budget.outcome(attempt).orElseThrow());
        assertEquals(20L, total("input_tokens"));
        assertEquals(40L, total("charged_tokens"));
        assertEquals(40L, total("charged_usd_micros"));
        denies(ATTEMPT_CONFLICT, () -> budget.reserveForDispatch(retry(attempt)));
        assertTrue(budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void acceptedObservationCanCompleteCumulativeOverageEvidence() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 10L, 10L, null));
        var conflict = report(Outcome.FAILED, Reason.PROVIDER_ERROR, 25L, 5L, 20L);
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, conflict));
        assertRecordedConflict(conflict, false);

        var accepted = report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, null, 25L, null);
        budget.reconcile(attempt, accepted);

        assertEquals(Boolean.TRUE, jdbc.queryForObject("""
                SELECT exceeds_bound AND NOT reconciliation_conflict FROM provider_usage_reports WHERE report_id = ?
                """, Boolean.class, accepted.id()));
        assertEquals(10L, total("input_tokens"));
        assertEquals(25L, total("output_tokens"));
        assertEquals(40L, total("charged_tokens"));
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1)));
    }

    @Test void replayingConflictingPartialReportsDoesNotDuplicateEvidence() {
        limits(100, 100, 100, 100, 100);
        var budget = budget();
        var attempt = attempt(FIRST, 1, "model-a", 40, 40);
        assertTrue(budget.reserveForDispatch(attempt));
        budget.reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 10L, 10L, 20L));
        var first = report(Outcome.UNKNOWN, Reason.TIMEOUT, 25L, null, null);
        var second = report(Outcome.UNKNOWN, Reason.TIMEOUT, null, 25L, null);

        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, first));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, first));
        assertRecordedConflict(first, false);
        denies(REPORT_CONFLICT, () -> budget.reconcile(attempt, second));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, first));
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, second));
        assertRecordedConflict(second, true);
        assertEquals(3, count("provider_usage_reports"));
        assertEquals(20L, total("charged_tokens"));
        assertEquals(20L, total("charged_usd_micros"));
        assertTrue(new MeteredProviderCalls(budget).dispatch(attempt, () -> fail("Replay reached provider")).isEmpty());
        var next = attempt(OTHER_INSTALLATION, 1, "model-b", 1, 1);
        denies(ACCOUNTING_HOLD, () -> budget.reserveForDispatch(next));

        jdbc.update("""
                UPDATE provider_budget_policy
                SET cleared_through_report = (SELECT max(report_sequence) FROM provider_usage_reports WHERE exceeds_bound)
                """);
        denies(REPORT_CONFLICT, () -> budget().reconcile(attempt, second));
        assertEquals(3, count("provider_usage_reports"));
        assertTrue(budget.reserveForDispatch(next));
    }

    private void assertRecordedConflict(Report report, boolean overage) {
        var recorded = jdbc.queryForObject("""
                SELECT input_tokens, output_tokens, usd_micros FROM provider_usage_reports
                WHERE report_id = ? AND reconciliation_conflict AND exceeds_bound = ?
                """, (row, index) -> new Usage(row.getObject("input_tokens", Long.class),
                row.getObject("output_tokens", Long.class), row.getObject("usd_micros", Long.class)), report.id(), overage);
        assertEquals(report.usage(), recorded);
    }

    @Test void tokenCeilingRejectsOvercommitAndObservedOverageStopsAllFutureAdmissions() {
        limits(50, 100, 100, 100, 100);
        var attempt = attempt(FIRST, 1, "model-a", 40, 1);
        assertTrue(budget().reserveForDispatch(attempt));
        denies(GLOBAL_LIMIT, () -> budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "b", 11, 1)));
        budget().reconcile(attempt, report(Outcome.UNKNOWN, Reason.USAGE_UNAVAILABLE, 41L, null, null));
        assertEquals(41L, total("charged_tokens"));
        denies(ACCOUNTING_HOLD, () -> budget().reserveForDispatch(attempt(OTHER_INSTALLATION, 1, "b", 1, 1)));
        budget().reconcile(attempt, report(Outcome.SUCCEEDED, Reason.COMPLETED, 41L, 10L, 2L));
        assertEquals(51L, total("charged_tokens"));
        assertEquals(2L, total("charged_usd_micros"));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM provider_usage_reports WHERE exceeds_bound", Integer.class));
    }

    @Test void lateReconciliationStaysInAdmissionDayAndKeysDoNotResetAtMidnight() {
        limits(10, 10, 100, 100, 100);
        var prior = attempt(FIRST, 1, "a", 10, 10);
        assertTrue(budget().reserveForDispatch(prior));
        // Represent a permit admitted yesterday without waiting for the wall clock to roll over.
        jdbc.update("""
                UPDATE provider_usage_attempts
                SET budget_day = budget_day - 1, admitted_at = admitted_at - interval '24 hours'
                WHERE invocation_id = ?
                """, prior.invocationId());
        assertTrue(budget().reserveForDispatch(attempt(FIRST, 1, "b", 10, 10)));
        assertFalse(budget().reserveForDispatch(prior));
        var rebound = new Attempt(prior.invocationId(), prior.ordinal(), prior.attribution(), 9, 10);
        denies(ATTEMPT_CONFLICT, () -> budget().reserveForDispatch(rebound));
        budget().reconcile(prior, report(Outcome.FAILED, Reason.PROVIDER_ERROR, 3L, 2L, 6L));
        assertEquals(10L, jdbc.queryForObject("""
                SELECT charged_usd_micros FROM provider_usage_attempts
                WHERE budget_day = (clock_timestamp() AT TIME ZONE 'UTC')::date
                """, Long.class));
        assertEquals(16L, total("charged_usd_micros"));
    }

    private JdbcProviderBudget budget() {
        var authorization = new RepositoryAuthorization(Set.of(FIRST, OTHER_REPO, OTHER_INSTALLATION, REINSTALLED),
                new JdbcInstallationAuthorization(jdbc));
        return new JdbcProviderBudget(jdbc, manager, authorization);
    }

    private Attempt attempt(RepositoryScope scope, int pr, String model, long tokens, long cost) {
        var attribution = new Attribution(new PullRequestId(scope, pr), SHA, scope.equals(FIRST) ? "one" : "two",
                model, "billing-account", LocalDate.of(2026, 11, 1));
        return new Attempt(UUID.randomUUID(), 1, attribution, tokens, cost);
    }

    private Attempt retry(Attempt attempt) {
        return new Attempt(attempt.invocationId(), attempt.ordinal() + 1, attempt.attribution(), 70, 70);
    }

    private Report report(Outcome outcome, Reason reason, Long input, Long output, Long cost) {
        return new Report(UUID.randomUUID(), outcome, reason, new Usage(input, output, cost));
    }

    private void limits(long globalTokens, long globalCost, long installation, long repository, long pr) {
        jdbc.update("""
                UPDATE provider_budget_policy SET global_tokens = ?, global_usd_micros = ?,
                    installation_tokens = ?, installation_usd_micros = ?, repository_tokens = ?,
                    repository_usd_micros = ?, pr_tokens = ?, pr_usd_micros = ?
                """, globalTokens, globalCost, installation, installation, repository, repository, pr, pr);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long total(String column) {
        return jdbc.queryForObject("SELECT sum(" + column + ") FROM provider_usage_attempts", Long.class);
    }

    private Failure denies(Failure.Code code, Runnable action) {
        var failure = assertThrows(Failure.class, action::run);
        assertEquals(code, failure.code());
        return failure;
    }
}
