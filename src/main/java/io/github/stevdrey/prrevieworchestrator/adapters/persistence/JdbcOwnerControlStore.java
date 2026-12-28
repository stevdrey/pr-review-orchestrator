package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import static io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Action.*;
import static io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Outcome.*;

import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.GeneralFeedback;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.*;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestReview;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewConflict;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewTransition;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(prefix = "orchestrator.owner", name = "enabled", havingValue = "true")
public class JdbcOwnerControlStore implements OwnerControlStore {
    private static final int PAGE_SIZE = 10;
    private static final Duration DEADLINE = Duration.ofSeconds(3);
    /** Outlasts a 45-second send holding the PR lock, then another holding the shared policy lock. */
    private static final Duration SWITCH_DEADLINE = Duration.ofSeconds(100);
    private final JdbcTemplate jdbc;
    private final RepositoryAuthorization authorization;
    private final JdbcReviewStateStore states;
    private final JdbcGeneralFeedbackStore feedback;
    private final JdbcRepositoryPolicy policy;

    public JdbcOwnerControlStore(JdbcTemplate jdbc, RepositoryAuthorization authorization,
            JdbcReviewStateStore states, JdbcGeneralFeedbackStore feedback) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.states = states;
        this.feedback = feedback;
        this.policy = new JdbcRepositoryPolicy(jdbc);
    }

    private record Grant(UUID id, long actor, Instant expires) {}
    private record Session(Grant grant, PullRequestReview review, ReviewSwitch reviews, boolean policyHeld) {}

    private <T> T locked(Login login, PullRequestId pr, boolean editingSwitch, Function<Session, T> work) {
        return session(login, pr, editingSwitch ? SWITCH_DEADLINE : DEADLINE, () -> {
            // Same order as request admission and final send. Never upgrade a shared policy lock.
            PostgresLocks.lockPr(jdbc, pr);
            policy.lock(pr.scope(), editingSwitch);
        }, work);
    }

    private <T> T session(Login login, PullRequestId pr, Duration deadline, Runnable locks, Function<Session, T> work) {
        return states.transaction(deadline, () -> authorization.requireAuthorized(pr.scope()), () -> {
            var grant = jdbc.query("""
                    SELECT id, actor_id, expires_at FROM owner_grants
                    WHERE token_sha256 = ? AND actor_id = ? AND installation_id = ? AND repository_id = ?
                        AND owner_role = 'OWNER' AND revoked_at IS NULL
                        AND issued_at <= clock_timestamp() AND expires_at > clock_timestamp() FOR SHARE
                    """, (rs, row) -> new Grant(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant()),
                    login.digest(), login.actor(), pr.scope().installationId(), pr.scope().repositoryId())
                    .stream().findFirst().orElseThrow(AuthorizationDenied::new);
            locks.run();
            requireLive(grant.expires());
            var review = states.load(pr, false).orElseThrow(() -> new ReviewConflict(ReviewConflict.Code.NOT_FOUND));
            T result = work.apply(new Session(grant, review, policy.reviewSwitch(pr.scope()), policy.current(pr.scope()).held()));
            requireLive(grant.expires());
            return result;
        });
    }

    private void requireLive(Instant until) {
        if (!policy.now().isBefore(until)) throw new AuthorizationDenied();
    }

    @Override
    public View read(Login login, PullRequestId pr, UUID after) {
        // Stay readable while a send holds the locks. Every decision rechecks its signed target under them.
        return session(login, pr, DEADLINE, () -> {}, session -> {
            var rows = findings(session.review(), after, null);
            var page = rows.stream().limit(PAGE_SIZE).toList();
            return new View(session.review(), session.grant().expires(), session.reviews(), session.policyHeld(),
                    approval(session), page, rows.size() > PAGE_SIZE ? page.getLast().id() : null, history(pr));
        });
    }

    private List<Finding> findings(PullRequestReview review, UUID after, UUID target) {
        return EffectiveFindings.query(jdbc, review.pr(), review.headSha(), """
                SELECT e.stable_finding_id, f.evidence_snapshot_id, e.source_kind, e.severity, e.status
                FROM effective e JOIN findings f ON f.id = e.id
                WHERE e.stable_finding_id IS NOT NULL
                    AND (?::uuid IS NULL OR e.stable_finding_id > ?)
                    AND (?::uuid IS NULL OR e.stable_finding_id = ?)
                    AND NOT EXISTS (SELECT 1 FROM effective_inline_findings i
                        WHERE i.stable_finding_id = e.stable_finding_id AND i.id <> e.id)
                    AND NOT EXISTS (SELECT 1 FROM general_effective g
                        WHERE g.stable_finding_id = e.stable_finding_id AND g.id <> e.id)
                ORDER BY e.stable_finding_id LIMIT ?
                """, (rs, row) -> new Finding(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getString(4), rs.getString(5)), after, after, target, target, PAGE_SIZE + 1);
    }

    private List<Entry> history(PullRequestId pr) {
        return jdbc.query("""
                SELECT command_id, occurred_at, actor_id, pr_number, head_sha, head_version, action, target_id, reason, outcome
                FROM owner_actions WHERE installation_id = ? AND repository_id = ?
                    AND (pr_number = ? OR action IN ('STOP_REVIEWS', 'RESTORE_REVIEWS'))
                ORDER BY action_order DESC LIMIT 20
                """, (rs, row) -> new Entry(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), rs.getLong(3),
                rs.getInt(4), rs.getString(5), rs.getLong(6), Action.valueOf(rs.getString(7)), rs.getObject(8, UUID.class),
                rs.getString(9), Outcome.valueOf(rs.getString(10))),
                pr.scope().installationId(), pr.scope().repositoryId(), pr.number());
    }

    private Approval approval(Session session) {
        var review = session.review();
        var pr = review.pr();
        return jdbc.query("""
                SELECT command_id, approval_until FROM owner_actions a
                WHERE grant_id = ? AND pr_number = ? AND head_sha = ? AND head_version = ?
                    AND action = 'APPROVE_RESUME' AND outcome = 'APPLIED' AND approval_until > clock_timestamp()
                    AND NOT EXISTS (SELECT 1 FROM owner_actions used
                        WHERE used.target_id = a.command_id AND used.outcome = 'APPLIED'
                            AND used.action IN ('CANCEL_APPROVAL', 'RESUME'))
                    AND NOT EXISTS (SELECT 1 FROM owner_review_switches s
                        WHERE (s.installation_id, s.repository_id) = (a.installation_id, a.repository_id)
                            AND s.action_order > a.action_order)
                ORDER BY action_order DESC LIMIT 1
                """, (rs, row) -> new Approval(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant()),
                session.grant().id(), pr.number(), review.headSha(), review.version()).stream().findFirst().orElse(null);
    }

    @Override
    public Optional<Outcome> preflight(Login login, PullRequestId pr, OwnerCommand command) {
        return locked(login, pr, false, session -> checkLocal(session, command));
    }

    @Override
    public Outcome decide(Login login, PullRequestId pr, OwnerCommand command, Optional<Head> observed) {
        return locked(login, pr, command.intent().action().changesSwitch(), session -> {
            var known = checkLocal(session, command);
            if (known.isPresent()) return known.get();
            var action = command.intent().action();
            var approval = action == RESUME || action == CANCEL_APPROVAL || action == APPROVE_RESUME
                    ? approval(session) : null;
            var outcome = command.remoteRejection(pr, observed).orElseGet(() -> apply(session, command, approval));
            audit(session, command, outcome);
            if (outcome == APPLIED && action == RESUME) requireLive(approval.until());
            return outcome;
        });
    }

    private Optional<Outcome> checkLocal(Session session, OwnerCommand command) {
        var intent = command.intent();
        var review = session.review();
        var pr = review.pr();
        var previous = jdbc.query("""
                SELECT outcome, grant_id = ? AND pr_number = ? AND head_sha = ? AND head_version = ? AND action = ?
                    AND reason = ? AND target_id IS NOT DISTINCT FROM ?::uuid AND snapshot_id IS NOT DISTINCT FROM ?::uuid
                FROM owner_actions WHERE command_id = ?
                """, (rs, row) -> {
                    if (!rs.getBoolean(2)) throw new ReviewConflict(ReviewConflict.Code.TRANSITION_ID_REUSED);
                    return Outcome.valueOf(rs.getString(1));
                }, session.grant().id(), pr.number(), intent.head(), intent.version(), intent.action().name(),
                command.reason(), intent.target(), intent.snapshot(), intent.id());
        if (!previous.isEmpty()) return Optional.of(previous.getFirst());

        if (review.headSha().equals(intent.head()) && review.version() == intent.version()) return Optional.empty();
        var stale = review.headSha().equals(intent.head()) ? STALE_VERSION : STALE_HEAD;
        audit(session, command, stale);
        return Optional.of(stale);
    }

    private void audit(Session session, OwnerCommand command, Outcome result) {
        var intent = command.intent();
        var pr = session.review().pr();
        jdbc.update("""
                INSERT INTO owner_actions (command_id, grant_id, actor_id, installation_id, repository_id, pr_number,
                    head_sha, head_version, action, reason, target_id, snapshot_id, outcome, occurred_at, approval_until)
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, stamp,
                    CASE WHEN ? THEN least(stamp + interval '5 minutes', ?::timestamptz) END
                FROM (SELECT clock_timestamp() AS stamp) observed
                """, intent.id(), session.grant().id(), session.grant().actor(), pr.scope().installationId(),
                pr.scope().repositoryId(), pr.number(), intent.head(), intent.version(), intent.action().name(),
                command.reason(), intent.target(), intent.snapshot(), result.name(),
                intent.action() == APPROVE_RESUME && result == APPLIED, Timestamp.from(session.grant().expires()));
    }

    private Outcome apply(Session session, OwnerCommand command, Approval approval) {
        var intent = command.intent();
        var review = session.review();
        boolean paused = review.state() == PullRequestReview.State.PAUSED;
        boolean held = session.reviews().stopped() || session.policyHeld();
        return switch (intent.action()) {
            case STOP_REVIEWS, RESTORE_REVIEWS ->
                Objects.equals(session.reviews().id(), intent.target())
                        && session.reviews().stopped() == (intent.action() == RESTORE_REVIEWS) ? APPLIED : STALE_TARGET;
            case PAUSE -> paused ? GUARD_REJECTED : transition(review, intent);
            case APPROVE_RESUME -> paused && !held && approval == null ? APPLIED : GUARD_REJECTED;
            case CANCEL_APPROVAL, RESUME -> {
                if (approval == null || !approval.id().equals(intent.target())) yield STALE_TARGET;
                if (intent.action() == CANCEL_APPROVAL) yield APPLIED;
                if (!paused || held) yield GUARD_REJECTED;
                yield transition(review, intent);
            }
            case ACKNOWLEDGE, DISMISS -> dispose(session, command);
        };
    }

    private Outcome transition(PullRequestReview review, Intent intent) {
        boolean resume = intent.action() == RESUME;
        var transition = new ReviewTransition(intent.id(), intent.version(), intent.head(),
                resume ? ReviewTransition.Action.RESUME : ReviewTransition.Action.PAUSE, null,
                new ReviewTransition.Gates(resume, false, false, false, false, review.ci()));
        PullRequestReview next;
        try {
            // applyLocked rechecks actual persisted findings before restoring readiness.
            next = states.applyLocked(review.pr(), transition, null);
        } catch (ReviewConflict conflict) {
            if (conflict.code() == ReviewConflict.Code.GUARD_REJECTED) return GUARD_REJECTED;
            throw conflict;
        }
        if (resume) states.reconcilePlannedStartLocked(next, null);
        return APPLIED;
    }

    private Outcome dispose(Session session, OwnerCommand command) {
        var intent = command.intent();
        var rows = findings(session.review(), null, intent.target());
        if (rows.size() != 1) return STALE_TARGET;
        var finding = rows.getFirst();
        if (!intent.snapshot().equals(finding.snapshot()) || !("OPEN".equals(finding.status())
                || intent.action() == DISMISS && "ACKNOWLEDGED".equals(finding.status()))) return STALE_TARGET;
        // The inline projection reads the new journal row. Thread resolution and verification stay independent.
        if (finding.kind().equals("REVIEW_COMMENT")) return APPLIED;
        var disposition = new GeneralFeedback.Disposition(intent.id(), intent.target(), intent.snapshot(),
                intent.head(), intent.version(), GeneralFeedback.Action.valueOf(intent.action().name()),
                "owner:" + session.grant().actor(), command.reason(), null);
        try {
            return feedback.disposeLocked(session.review().pr(), disposition) ? APPLIED : STALE_TARGET;
        } catch (ReviewEvidence.Conflict conflict) {
            return STALE_TARGET;
        }
    }
}
