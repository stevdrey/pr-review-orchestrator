package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.CleanupUnconfirmed;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Status;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationStore;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;

public final class JdbcFindingPublicationStore implements FindingPublicationStore {
    private static final Duration CLAIM_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(45);
    // Managed-branch permit commit, POST, final head read, token revocation and local commit margin.
    private static final Duration EFFECT_WINDOW = Duration.ofSeconds(25);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JdbcReviewRequestStore requests;

    public JdbcFindingPublicationStore(JdbcTemplate jdbc, PlatformTransactionManager manager,
            JdbcReviewStateStore states) {
        this.jdbc = jdbc;
        transactions = new TransactionTemplate(manager);
        requests = new JdbcReviewRequestStore(jdbc, manager, states);
    }

    @Override
    public Optional<Receipt> settledReceipt(DeepReview.Input input, DeepReview.Result result, Runnable authorize) {
        requireIndependentTransaction();
        try {
            return transactions.execute(status -> {
                PostgresDeadlines.apply(jdbc, CLAIM_TIMEOUT);
                authorize.run();
                return findReceipt(input, result, true);
            });
        } catch (RuntimeException failure) {
            throw ReviewRequestFailure.sanitized(failure);
        }
    }

    @Override
    public Receipt publish(DeepReview.Input input, DeepReview.Result result, Runnable authorize,
            Function<Runnable, Receipt> effect) {
        requireIndependentTransaction();
        try {
            var previous = claim(input, result, authorize);
            if (previous != null) return previous;
            return send(input, result, authorize, effect);
        } catch (CleanupUnconfirmed failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw ReviewRequestFailure.sanitized(failure);
        }
    }

    private Receipt claim(DeepReview.Input input, DeepReview.Result result, Runnable authorize) {
        var scope = input.pr().scope();
        var insertStarted = new AtomicBoolean();
        try {
            return transactions.execute(status -> {
                PostgresDeadlines.apply(jdbc, CLAIM_TIMEOUT);
                authorize.run();
                PostgresLocks.lockPr(jdbc, input.pr());
                var saved = findReceipt(input, result, false);
                if (saved.isPresent()) return saved.orElseThrow();
                requests.publicationGuard(input, result).run();
                insertStarted.set(true);
                jdbc.update("""
                        INSERT INTO finding_publications (request_id, installation_id, repository_id, pr_number,
                            base_sha, head_sha, provider) VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, result.requestId(), scope.installationId(), scope.repositoryId(), input.pr().number(),
                        input.baseSha(), input.headSha(), result.provider());
                return null;
            });
        } catch (RuntimeException failure) {
            if (insertStarted.get()) requireClaimAbsent(input, result);
            throw failure;
        }
    }

    private void requireClaimAbsent(DeepReview.Input input, DeepReview.Result result) {
        try {
            var present = transactions.execute(status -> {
                PostgresDeadlines.apply(jdbc, CLAIM_TIMEOUT);
                // The inserting transaction owns the same lock through COMMIT or rollback.
                PostgresLocks.lockPr(jdbc, input.pr());
                return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM finding_publications WHERE request_id = ?)",
                        Boolean.class, result.requestId());
            });
            if (Boolean.FALSE.equals(present)) return;
        } catch (RuntimeException ignored) {
            // An unavailable read cannot establish rollback.
        }
        throw new CleanupUnconfirmed();
    }

    private Optional<Receipt> findReceipt(DeepReview.Input input, DeepReview.Result result, boolean settledOnly) {
        var scope = input.pr().scope();
        return jdbc.query("""
                SELECT p.status, p.review_id, EXISTS (
                    SELECT 1 FROM managed_review_branch_operations b
                    WHERE b.kind = 'PUBLISH' AND b.operation_id = p.request_id
                      AND b.repository_id = p.repository_id AND b.expected_head = p.head_sha
                      AND b.state = 'IN_FLIGHT'
                ) AS branch_held
                FROM finding_publications p
                WHERE (p.installation_id, p.repository_id, p.pr_number, p.base_sha, p.head_sha, p.provider)
                    = (?, ?, ?, ?, ?, ?)
                  AND (NOT ? OR p.review_id IS NOT NULL)
                """, (rs, row) -> switch (rs.getString("status")) {
                    case "PUBLISHED" -> new Receipt(Status.DUPLICATE, rs.getLong("review_id"), rs.getBoolean("branch_held"));
                    case "HEAD_UNCONFIRMED" -> new Receipt(Status.HEAD_UNCONFIRMED, rs.getLong("review_id"));
                    case "BASE_UNCONFIRMED" ->
                            new Receipt(Status.BASE_UNCONFIRMED, rs.getLong("review_id"), rs.getBoolean("branch_held"));
                    default -> throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                }, scope.installationId(), scope.repositoryId(), input.pr().number(),
                input.baseSha(), input.headSha(), result.provider(), settledOnly).stream().findFirst();
    }

    private void requireIndependentTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new ReviewRequestFailure(POLICY_DENIED);
    }

    private Receipt send(DeepReview.Input input, DeepReview.Result result, Runnable authorize,
            Function<Runnable, Receipt> effect) {
        long deadline = System.nanoTime() + SEND_TIMEOUT.toNanos();
        var permitted = new AtomicBoolean();
        try {
            return transactions.execute(status -> {
                jdbc.execute("SET LOCAL idle_in_transaction_session_timeout = 0");
                PostgresDeadlines.apply(jdbc, SEND_TIMEOUT);
                authorize.run();
                PostgresLocks.lockPr(jdbc, input.pr());
                var policy = requests.publicationGuard(input, result);
                policy.run();
                var receipt = effect.apply(() -> {
                    policy.run();
                    if (deadline - System.nanoTime() < EFFECT_WINDOW.toNanos()) {
                        throw new ReviewRequestFailure(REMOTE_UNAVAILABLE);
                    }
                    if (!permitted.compareAndSet(false, true)) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                });
                if (!permitted.get() || receipt.reviewId() == null || receipt.reviewId() <= 0
                        || receipt.status() != Status.PUBLISHED && receipt.status() != Status.HEAD_UNCONFIRMED
                            && receipt.status() != Status.BASE_UNCONFIRMED
                        || jdbc.update("""
                        UPDATE finding_publications SET status = ?, review_id = ?
                        WHERE request_id = ? AND status = 'ATTEMPTED'
                        """, receipt.status().name(), receipt.reviewId(), result.requestId()) != 1) {
                    throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                }
                return receipt;
            });
        } catch (RuntimeException failure) {
            // A definitive remote rejection proves the write did not happen, like a pre-send failure.
            boolean rejected = permitted.get() && failure instanceof ReviewRequestFailure known
                    && known.code() == REMOTE_REJECTED;
            if (permitted.get() && !rejected) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            // Only this invocation owns the permit. It can release it after a proven unsent outcome.
            try {
                // Commit the proof independently of cleanup. The branch fence retains it even if
                // either subsequent deletion fails.
                if (rejected) recordRejection(result);
                transactions.executeWithoutResult(status -> {
                    PostgresDeadlines.apply(jdbc, CLAIM_TIMEOUT);
                    jdbc.update("DELETE FROM finding_publications WHERE request_id = ? AND status = 'ATTEMPTED'",
                            result.requestId());
                });
            } catch (RuntimeException ignored) {
                // The outer gate must retain the exact branch fence if V28 cleanup cannot be confirmed.
                throw new CleanupUnconfirmed();
            }
            throw failure;
        }
    }

    private void recordRejection(DeepReview.Result result) {
        transactions.executeWithoutResult(status -> {
            PostgresDeadlines.apply(jdbc, CLAIM_TIMEOUT);
            int recorded = jdbc.update("""
                    UPDATE managed_review_branch_operations b SET publication_rejected_at = clock_timestamp()
                    FROM finding_publications p
                    WHERE b.kind = 'PUBLISH' AND b.state = 'IN_FLIGHT' AND b.operation_id = ?
                      AND p.request_id = b.operation_id AND p.repository_id = b.repository_id
                      AND p.head_sha = b.expected_head AND p.status = 'ATTEMPTED'
                      AND p.attempted_at >= b.created_at
                    """, result.requestId());
            if (recorded != 1) throw new CleanupUnconfirmed();
        });
    }
}
