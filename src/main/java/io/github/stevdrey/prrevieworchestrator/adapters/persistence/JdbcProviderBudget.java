package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationUnavailable;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.*;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.ports.ProviderBudget;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Failure.Code.*;

/** Serializes accounting changes in short transactions. No provider I/O holds the accounting lock. */
public final class JdbcProviderBudget implements ProviderBudget {
    private final JdbcTemplate jdbc;
    private final RepositoryAuthorization authorization;
    private final TransactionTemplate transactions;

    public JdbcProviderBudget(JdbcTemplate jdbc, PlatformTransactionManager manager, RepositoryAuthorization authorization) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.authorization = Objects.requireNonNull(authorization);
        PostgresDeadlines.requireTransactionTimeout(jdbc, "provider budget");
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(5);
    }

    @Override public boolean reserveForDispatch(Attempt attempt) {
        Objects.requireNonNull(attempt);
        var admission = transaction(() -> {
            var scope = attempt.attribution().pr().scope();
            // JdbcInstallationAuthorization holds FOR SHARE locks until this transaction ends, so a
            // concurrent revocation waits for the admission to commit.
            authorization.requireAuthorized(scope);
            Policy policy = lockPolicy();
            var existing = load(attempt.invocationId(), attempt.ordinal());
            if (existing != null) {
                requireSameAttempt(attempt, existing);
                return new Admission(false, null);
            }
            if (attempt.ordinal() > 1) requireRetryablePredecessor(attempt);
            boolean held = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM provider_usage_reports WHERE exceeds_bound AND report_sequence > ?
                    )
                    """, Boolean.class, policy.clearedThroughReport()));
            // Select the database time after acquiring the lock, including when waiting across midnight.
            var now = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
            var day = now.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
            Failure.Code denial = held ? ACCOUNTING_HOLD : capacityDenial(attempt, day, policy);
            if (denial != null) {
                jdbc.update("""
                        INSERT INTO provider_budget_denials (invocation_id, ordinal, budget_day, reason,
                            installation_id, repository_id, pr_number, head_sha, denied_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                        """, attempt.invocationId(), attempt.ordinal(), day, denial.name(), scope.installationId(),
                        scope.repositoryId(), attempt.attribution().pr().number(), attempt.attribution().headSha(), now);
                return new Admission(false, denial);
            }
            insertAttempt(attempt, now, day);
            return new Admission(true, null);
        });
        // Commit the operator evidence before returning the denial. No permit was created.
        if (admission.denial() != null) throw new Failure(admission.denial());
        return admission.reserved();
    }

    private record Admission(boolean reserved, Failure.Code denial) {}

    @Override public void reconcile(Attempt attempt, Report report) {
        Objects.requireNonNull(attempt);
        Objects.requireNonNull(report);
        boolean conflict = transaction(() -> {
            // Allow reconciliation even after repository access is revoked. This changes accounting only.
            lockPolicy();
            var stored = load(attempt.invocationId(), attempt.ordinal());
            requireSameAttempt(attempt, stored);
            var previous = findReport(attempt, report.id());
            if (previous != null) {
                return !previous.report().equals(report) || previous.conflict();
            }
            if (stored.outcome() != null && stored.outcome().terminal()) {
                // A stale partial snapshot may arrive after settlement. Record it without changing balances.
                if (report.outcome() != Outcome.UNKNOWN || !covers(stored.usage(), report.usage())) {
                    return recordConflict(attempt, stored.usage(), report);
                }
                insertReport(attempt, report, false, false);
                return false;
            }

            Usage usage;
            try {
                usage = cumulativeUsage(stored.usage(), report);
            } catch (Failure inconsistent) {
                return recordConflict(attempt, stored.usage(), report);
            }
            long chargedTokens = usage.knownTokens();
            long chargedUsdMicros = usage.knownUsdMicros();
            if (report.outcome() == Outcome.UNKNOWN) {
                chargedTokens = Math.max(chargedTokens, attempt.maxTokens());
                chargedUsdMicros = Math.max(chargedUsdMicros, attempt.maxUsdMicros());
            } else if (report.outcome() == Outcome.NOT_SENT && (chargedTokens != 0 || chargedUsdMicros != 0)) {
                return recordConflict(attempt, stored.usage(), report);
            }

            boolean overage = exceedsBound(attempt, usage)
                    || addsCumulativeTokenOverage(attempt, stored.usage(), report.usage());
            insertReport(attempt, report, overage, false);
            jdbc.update("""
                    UPDATE provider_usage_attempts
                    SET outcome = ?, input_tokens = ?, output_tokens = ?, usd_micros = ?,
                        charged_tokens = ?, charged_usd_micros = ?
                    WHERE invocation_id = ? AND ordinal = ?
                    """, report.outcome().name(), usage.inputTokens(), usage.outputTokens(), usage.usdMicros(),
                    chargedTokens, chargedUsdMicros, attempt.invocationId(), attempt.ordinal());
            return false;
        });
        // Commit the evidence and any accounting hold before returning the conflict.
        if (conflict) throw new Failure(REPORT_CONFLICT);
    }

    @Override public Optional<Outcome> outcome(Attempt attempt) {
        Objects.requireNonNull(attempt);
        return transaction(() -> {
            var stored = load(attempt.invocationId(), attempt.ordinal());
            requireSameAttempt(attempt, stored);
            return Optional.ofNullable(stored.outcome());
        });
    }

    private boolean recordConflict(Attempt attempt, Usage stored, Report report) {
        var observed = report.usage();
        boolean overage = exceedsBound(attempt, observed) || addsCumulativeTokenOverage(attempt, stored, observed);
        insertReport(attempt, report, overage, true);
        return true;
    }

    private boolean exceedsBound(Attempt attempt, Usage usage) {
        return usage.knownTokens() > attempt.maxTokens() || usage.knownUsdMicros() > attempt.maxUsdMicros();
    }

    private boolean addsCumulativeTokenOverage(Attempt attempt, Usage stored, Usage observed) {
        if (covers(stored.inputTokens(), observed.inputTokens())
                && covers(stored.outputTokens(), observed.outputTokens())) return false;
        // Accepted observations are already summarized by the attempt. Include rejected evidence under the policy lock.
        var priorConflicts = jdbc.queryForObject("""
                SELECT coalesce(max(input_tokens), 0) AS input_tokens,
                    coalesce(max(output_tokens), 0) AS output_tokens
                FROM provider_usage_reports
                WHERE invocation_id = ? AND ordinal = ? AND reconciliation_conflict
                """, (rs, row) -> new TokenMaxima(rs.getLong("input_tokens"), rs.getLong("output_tokens")),
                attempt.invocationId(), attempt.ordinal());
        long priorInput = Math.max(priorConflicts.input(), Objects.requireNonNullElse(stored.inputTokens(), 0L));
        long priorOutput = Math.max(priorConflicts.output(), Objects.requireNonNullElse(stored.outputTokens(), 0L));
        long input = Math.max(priorInput, Objects.requireNonNullElse(observed.inputTokens(), 0L));
        long output = Math.max(priorOutput, Objects.requireNonNullElse(observed.outputTokens(), 0L));
        // Compare without summing the maxima, which can exceed the range of a single Usage.
        return (input > priorInput || output > priorOutput) && input > attempt.maxTokens() - output;
    }

    private void insertReport(Attempt attempt, Report report, boolean exceedsBound, boolean conflict) {
        jdbc.update("""
                INSERT INTO provider_usage_reports (invocation_id, ordinal, report_id, outcome, reason,
                    input_tokens, output_tokens, usd_micros, exceeds_bound, reconciliation_conflict)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, attempt.invocationId(), attempt.ordinal(), report.id(), report.outcome().name(),
                report.reason().name(), report.usage().inputTokens(), report.usage().outputTokens(),
                report.usage().usdMicros(), exceedsBound, conflict);
    }

    private static boolean covers(Usage stored, Usage reported) {
        return covers(stored.inputTokens(), reported.inputTokens())
                && covers(stored.outputTokens(), reported.outputTokens())
                && covers(stored.usdMicros(), reported.usdMicros());
    }

    private static boolean covers(Long stored, Long reported) {
        return reported == null || (stored != null && reported <= stored);
    }

    private <T> T transaction(Supplier<T> operation) {
        try {
            return transactions.execute(status -> {
                PostgresDeadlines.apply(jdbc, Duration.ofSeconds(5));
                return operation.get();
            });
        } catch (Failure | AuthorizationDenied | AuthorizationUnavailable known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new Failure(STORE_UNAVAILABLE);
        }
    }

    private Policy lockPolicy() {
        return jdbc.queryForObject("""
                SELECT * FROM provider_budget_policy WHERE singleton FOR UPDATE
                """, (rs, row) -> new Policy(rs.getLong("cleared_through_report"),
                limit(rs, "global"), limit(rs, "installation"), limit(rs, "repository"), limit(rs, "pr")));
    }

    private Limit limit(ResultSet rs, String scope) throws SQLException {
        return new Limit(rs.getLong(scope + "_tokens"), rs.getLong(scope + "_usd_micros"));
    }

    private Failure.Code capacityDenial(Attempt attempt, LocalDate day, Policy policy) {
        var pr = attempt.attribution().pr();
        var used = jdbc.queryForObject("""
                SELECT
                    COALESCE(sum(charged_tokens), 0) AS global_tokens,
                    COALESCE(sum(charged_usd_micros), 0) AS global_usd_micros,
                    COALESCE(sum(charged_tokens) FILTER (WHERE in_installation), 0) AS installation_tokens,
                    COALESCE(sum(charged_usd_micros) FILTER (WHERE in_installation), 0) AS installation_usd_micros,
                    COALESCE(sum(charged_tokens) FILTER (WHERE in_repository), 0) AS repository_tokens,
                    COALESCE(sum(charged_usd_micros) FILTER (WHERE in_repository), 0) AS repository_usd_micros,
                    COALESCE(sum(charged_tokens) FILTER (WHERE in_pr), 0) AS pr_tokens,
                    COALESCE(sum(charged_usd_micros) FILTER (WHERE in_pr), 0) AS pr_usd_micros
                FROM (
                    SELECT charged_tokens, charged_usd_micros, installation_id = ? AS in_installation,
                        repository_id = ? AS in_repository, repository_id = ? AND pr_number = ? AS in_pr
                    FROM provider_usage_attempts WHERE budget_day = ?
                ) AS attempts
                """, (rs, row) -> new Totals(totals(rs, "global"), totals(rs, "installation"),
                totals(rs, "repository"), totals(rs, "pr")), pr.scope().installationId(),
                pr.scope().repositoryId(), pr.scope().repositoryId(), pr.number(), day);
        if (insufficient(attempt, used.global(), policy.global())) return GLOBAL_LIMIT;
        if (insufficient(attempt, used.installation(), policy.installation())) return INSTALLATION_LIMIT;
        if (insufficient(attempt, used.repository(), policy.repository())) return REPOSITORY_LIMIT;
        if (insufficient(attempt, used.pr(), policy.pr())) return PR_LIMIT;
        return null;
    }

    private Amount totals(ResultSet rs, String scope) throws SQLException {
        // PostgreSQL sum(bigint) returns numeric. Oversized totals must still deny new spend.
        return new Amount(rs.getBigDecimal(scope + "_tokens"), rs.getBigDecimal(scope + "_usd_micros"));
    }

    private boolean insufficient(Attempt attempt, Amount used, Limit limit) {
        return used.tokens().compareTo(BigDecimal.valueOf(limit.tokens() - attempt.maxTokens())) > 0
                || used.usdMicros().compareTo(BigDecimal.valueOf(limit.usdMicros() - attempt.maxUsdMicros())) > 0;
    }

    private void insertAttempt(Attempt attempt, OffsetDateTime now, LocalDate day) {
        var attribution = attempt.attribution();
        var pr = attribution.pr();
        jdbc.update("""
                INSERT INTO provider_usage_attempts (invocation_id, ordinal, installation_id, repository_id,
                    pr_number, head_sha, provider, model, billing_account, pricing_effective_date, admitted_at,
                    budget_day, max_tokens, max_usd_micros, charged_tokens, charged_usd_micros)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, attempt.invocationId(), attempt.ordinal(), pr.scope().installationId(), pr.scope().repositoryId(),
                pr.number(), attribution.headSha(), attribution.provider(), attribution.model(), attribution.billingAccount(),
                attribution.pricingEffectiveDate(), now, day, attempt.maxTokens(), attempt.maxUsdMicros(),
                attempt.maxTokens(), attempt.maxUsdMicros());
    }

    private StoredAttempt load(UUID id, int ordinal) {
        return jdbc.query("""
                SELECT * FROM provider_usage_attempts WHERE invocation_id = ? AND ordinal = ?
                """, (rs, row) -> {
                    var scope = new RepositoryScope(rs.getLong("installation_id"), rs.getLong("repository_id"));
                    var pr = new PullRequestId(scope, rs.getInt("pr_number"));
                    var attribution = new Attribution(pr, rs.getString("head_sha"), rs.getString("provider"),
                            rs.getString("model"), rs.getString("billing_account"),
                            rs.getObject("pricing_effective_date", LocalDate.class));
                    var attempt = new Attempt(id, ordinal, attribution, rs.getLong("max_tokens"), rs.getLong("max_usd_micros"));
                    var outcome = rs.getString("outcome");
                    return new StoredAttempt(attempt, outcome == null ? null : Outcome.valueOf(outcome), usage(rs));
                }, id, ordinal).stream().findFirst().orElse(null);
    }

    private StoredReport findReport(Attempt attempt, UUID id) {
        return jdbc.query("""
                SELECT outcome, reason, input_tokens, output_tokens, usd_micros, reconciliation_conflict
                FROM provider_usage_reports
                WHERE invocation_id = ? AND ordinal = ? AND report_id = ?
                """, (rs, row) -> new StoredReport(new Report(id, Outcome.valueOf(rs.getString("outcome")),
                Reason.valueOf(rs.getString("reason")), usage(rs)), rs.getBoolean("reconciliation_conflict")),
                attempt.invocationId(), attempt.ordinal(), id).stream().findFirst().orElse(null);
    }

    private Usage usage(ResultSet rs) throws SQLException {
        return new Usage(rs.getObject("input_tokens", Long.class), rs.getObject("output_tokens", Long.class),
                rs.getObject("usd_micros", Long.class));
    }

    private void requireRetryablePredecessor(Attempt attempt) {
        var prior = load(attempt.invocationId(), attempt.ordinal() - 1);
        if (prior == null || !prior.attempt().attribution().equals(attempt.attribution())
                || prior.outcome() == null || !prior.outcome().retryable()) {
            throw new Failure(ATTEMPT_CONFLICT);
        }
    }

    private void requireSameAttempt(Attempt attempt, StoredAttempt stored) {
        if (stored == null || !stored.attempt().equals(attempt)) throw new Failure(ATTEMPT_CONFLICT);
    }

    private Usage cumulativeUsage(Usage previous, Report report) {
        var reported = report.usage();
        boolean partial = report.outcome() == Outcome.UNKNOWN;
        try {
            return new Usage(cumulative(previous.inputTokens(), reported.inputTokens(), partial),
                    cumulative(previous.outputTokens(), reported.outputTokens(), partial),
                    cumulative(previous.usdMicros(), reported.usdMicros(), partial));
        } catch (IllegalArgumentException invalid) {
            throw new Failure(REPORT_CONFLICT);
        }
    }

    private Long cumulative(Long previous, Long reported, boolean partial) {
        if (reported == null) return previous;
        if (previous != null && reported < previous) {
            // Partial snapshots can arrive out of order and still report new facts in another dimension.
            if (partial) return previous;
            throw new Failure(REPORT_CONFLICT);
        }
        return reported;
    }

    private record Limit(long tokens, long usdMicros) {}
    private record Policy(long clearedThroughReport, Limit global, Limit installation, Limit repository, Limit pr) {}
    private record Amount(BigDecimal tokens, BigDecimal usdMicros) {}
    private record Totals(Amount global, Amount installation, Amount repository, Amount pr) {}
    private record StoredAttempt(Attempt attempt, Outcome outcome, Usage usage) {}
    private record StoredReport(Report report, boolean conflict) {}
    private record TokenMaxima(long input, long output) {}
}
