package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.ports.OperatorDashboard;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@ConditionalOnProperty(prefix = "orchestrator.dashboard", name = "enabled", havingValue = "true")
public class JdbcOperatorDashboard implements OperatorDashboard {
    private static final int PAGE_SIZE = 10;
    private static final String USAGE = """
            SELECT sum(measured_usd_micros) AS measured, coalesce(sum(charged_usd_micros), 0) AS charged,
                coalesce(sum(charged_tokens), 0) AS tokens, coalesce(sum(unresolved_attempts), 0) AS unresolved
            FROM operator_provider_usage
            WHERE installation_id = ? AND repository_id = ? AND budget_day = ?
            """;

    private final JdbcTemplate jdbc;
    private final RepositoryAuthorization authorization;

    public JdbcOperatorDashboard(JdbcTemplate jdbc, RepositoryAuthorization authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    private record Grant(RepositoryScope scope, Instant expires) {}

    // Read-only in effect. PostgreSQL needs a read-write transaction for the revocation locks.
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Snapshot read(long actor, String tokenDigest, Long installation, Long repository, Integer before) {
        PostgresDeadlines.apply(jdbc, Duration.ofSeconds(5));
        var grants = jdbc.query("""
                SELECT installation_id, repository_id, expires_at FROM dashboard_viewer_grants
                JOIN installation_repositories USING (installation_id, repository_id)
                JOIN installations USING (installation_id)
                WHERE actor_id = ? AND token_sha256 = ? AND viewer_role = 'VIEWER'
                    AND revoked_at IS NULL AND issued_at <= clock_timestamp() AND expires_at > clock_timestamp()
                    AND status = 'ACTIVE' AND enabled
                ORDER BY installation_id, repository_id FOR SHARE
                """, (rs, row) -> new Grant(new RepositoryScope(rs.getLong(1), rs.getLong(2)),
                rs.getTimestamp(3).toInstant()), actor, tokenDigest);
        var choices = new ArrayList<RepositoryScope>();
        Instant earliestExpiry = Instant.MAX;
        for (var grant : grants) {
            try {
                // Live membership is already locked by the join above.
                authorization.requireAllowlisted(grant.scope());
                choices.add(grant.scope());
                if (grant.expires().isBefore(earliestExpiry)) earliestExpiry = grant.expires();
            } catch (AuthorizationDenied ignored) {
                // Never advertise an out-of-deployment scope in the filters.
            }
        }
        var selected = choices.stream()
                .filter(s -> installation == null || s.installationId() == installation)
                .filter(s -> repository == null || s.repositoryId() == repository)
                .findFirst().orElseThrow(AuthorizationDenied::new);
        var now = jdbc.queryForObject("SELECT transaction_timestamp()", java.sql.Timestamp.class).toInstant();
        var day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        var total = jdbc.queryForObject(USAGE, (rs, row) -> usage(rs),
                selected.installationId(), selected.repositoryId(), day);
        var reviews = reviews(selected, day, before);
        // An accounting hold blocks every pair. Report a hold raised elsewhere first, without its source.
        var alerts = jdbc.query("""
                SELECT alert, reason, pr_number, head_sha, since, count(*) OVER () AS total FROM (
                    SELECT alert, reason, pr_number, head_sha, since, alert_key, false AS elsewhere
                    FROM operator_review_alerts WHERE installation_id = ? AND repository_id = ?
                    UNION ALL
                    SELECT 'ACCOUNTING_HOLD', 'DATABASE_WIDE', NULL, NULL, NULL, NULL, true
                    FROM operator_review_alerts WHERE alert = 'ACCOUNTING_HOLD'
                    HAVING bool_and((installation_id, repository_id) <> (?, ?))
                ) scoped
                ORDER BY elsewhere DESC, since DESC NULLS LAST, alert_key LIMIT 10
                """, (rs, row) -> new AlertRow(new Alert(rs.getString("alert"), rs.getString("reason"),
                rs.getObject("pr_number", Integer.class), rs.getString("head_sha"),
                rs.getTimestamp("since") == null ? null : rs.getTimestamp("since").toInstant()),
                rs.getLong("total")), selected.installationId(), selected.repositoryId(),
                selected.installationId(), selected.repositoryId());

        // A lock wait or a long query can outlive any grant shown in the navigation.
        var end = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
        if (!end.isBefore(earliestExpiry)) throw new AuthorizationDenied();
        // The alert feed uses the statement clock for daily denials. Never mix two UTC days.
        if (!day.equals(LocalDate.ofInstant(end, ZoneOffset.UTC))) throw new IllegalStateException("UTC day changed");
        return new Snapshot(now, List.copyOf(choices), selected, total, reviews.stream().limit(PAGE_SIZE).toList(),
                reviews.size() > PAGE_SIZE, alerts.stream().map(AlertRow::alert).toList(),
                alerts.isEmpty() ? 0 : alerts.getFirst().total());
    }

    private record AlertRow(Alert alert, long total) {}

    private List<Review> reviews(RepositoryScope scope, LocalDate day, Integer before) {
        return jdbc.query("""
                SELECT s.pr_number, s.head_sha, s.state, s.ci_status, s.intervention, u.*,
                    (SELECT count(*) FROM review_requests r WHERE (r.installation_id, r.repository_id,
                        r.pr_number, r.head_sha) = (s.installation_id, s.repository_id, s.pr_number, s.head_sha)) AS requests
                FROM pr_review_states s CROSS JOIN LATERAL (
                """ + USAGE + """
                    AND pr_number = s.pr_number
                ) u
                WHERE s.installation_id = ? AND s.repository_id = ? AND (CAST(? AS int) IS NULL OR s.pr_number < ?)
                ORDER BY s.pr_number DESC LIMIT ?
                """, (rs, row) -> {
                    int number = rs.getInt("pr_number");
                    String head = rs.getString("head_sha");
                    var groups = row == PAGE_SIZE ? List.<Findings>of() :
                            EffectiveFindings.query(jdbc, new PullRequestId(scope, number), head, """
                                    SELECT source_kind, severity, status, count(*) FROM effective
                                    GROUP BY source_kind, severity, status ORDER BY source_kind, severity, status
                                    """, (f, n) -> new Findings(f.getString(1), f.getString(2), f.getString(3), f.getLong(4)));
                    return new Review(number, head, rs.getString("state"), rs.getString("ci_status"),
                            rs.getString("intervention"), rs.getLong("requests"), usage(rs), groups);
                }, scope.installationId(), scope.repositoryId(), day, scope.installationId(), scope.repositoryId(),
                before, before, PAGE_SIZE + 1);
    }

    private Usage usage(ResultSet rs) throws SQLException {
        return new Usage(rs.getBigDecimal("measured"), rs.getBigDecimal("charged"),
                rs.getBigDecimal("tokens"), rs.getLong("unresolved"));
    }
}
