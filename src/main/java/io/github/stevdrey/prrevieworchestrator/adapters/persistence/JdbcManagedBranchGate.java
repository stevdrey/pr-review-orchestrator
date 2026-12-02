package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.CleanupUnconfirmed;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch.Advance;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchGate;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.*;

/** A committed permit excludes both operations even if a worker or its database session disappears. */
public final class JdbcManagedBranchGate implements ManagedBranchGate {
    private static final Duration DEADLINE = Duration.ofSeconds(5);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcManagedBranchGate(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        PostgresDeadlines.requireTransactionTimeout(jdbc, "managed review branch operations");
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setTimeout(Math.toIntExact(DEADLINE.toSeconds()));
    }

    @Override
    public <T> T publish(ManagedReviewBranch branch, UUID request, String expectedHead,
            Function<Runnable, T> operation, Predicate<T> terminal) {
        return run(new Permit(branch, request, "PUBLISH", expectedHead, null, null), operation, terminal, null);
    }

    @Override
    public boolean advance(ManagedReviewBranch branch, Advance command, Consumer<Runnable> operation) {
        return run(new Permit(branch, command.id(), "ADVANCE", command.expectedHead(), command.nextHead(), command.actorId()),
                send -> { operation.accept(send); return true; }, applied -> applied, false);
    }

    @Override
    public boolean confirmAdvance(ManagedReviewBranch branch, Advance command, Runnable verifyApplied) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new ReviewRequestFailure(POLICY_DENIED);
        var operation = transaction(() -> jdbc.query("""
                SELECT state, fence FROM managed_review_branch_operations
                WHERE kind = 'ADVANCE' AND operation_id = ? AND repository_id = ? AND branch_name = ?
                  AND expected_head = ? AND next_head = ? AND actor_id = ?
                """, (rs, row) -> new Recorded(rs.getString(1), rs.getObject(2, UUID.class)),
                command.id(), branch.repositoryId(), branch.name(), command.expectedHead(), command.nextHead(),
                command.actorId())).stream().findFirst().orElseThrow(() -> new ReviewRequestFailure(POLICY_DENIED));
        if ("ADVANCED".equals(operation.state())) return false;
        if (!"IN_FLIGHT".equals(operation.state())) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
        // No writer can start while this permit is unresolved. Recheck its identity at settlement.
        verifyApplied.run();
        finish(new Permit(branch, command.id(), "ADVANCE", command.expectedHead(), command.nextHead(),
                command.actorId(), operation.fence()), true);
        return true;
    }

    private <T> T run(Permit permit, Function<Runnable, T> operation, Predicate<T> terminal, T duplicate) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new ReviewRequestFailure(POLICY_DENIED);
        var entered = new AtomicBoolean();
        boolean acquired = false;
        T result;
        try {
            if (!transaction(() -> claim(permit))) return duplicate;
            acquired = true;
            result = operation.apply(() -> {
                if (!entered.compareAndSet(false, true)) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
                transaction(() -> {
                    changed(jdbc.update("""
                            UPDATE managed_review_branch_operations SET state = 'IN_FLIGHT'
                            WHERE kind = ? AND operation_id = ? AND fence = ? AND state = 'PREPARING'
                            """, permit.kind(), permit.id(), permit.fence()));
                    return null;
                });
            });
            if (permit.next() != null && !entered.get()) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
        } catch (RuntimeException failure) {
            if (acquired && permit.next() == null && failure instanceof CleanupUnconfirmed) {
                throw new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
            }
            if (acquired && !entered.get()) {
                try { finish(permit, false); } catch (RuntimeException ignored) { /* Preserve the permit. */ }
            }
            if (entered.get() && failure instanceof ReviewRequestFailure known && known.code() == REMOTE_REJECTED) {
                // GitHub definitively refused the write, so nothing changed remotely. Release the exact permit.
                try {
                    if (permit.next() != null) recordAdvanceRejection(permit);
                    release(permit, "IN_FLIGHT");
                } catch (RuntimeException ignored) {
                    throw new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
                }
                throw new ReviewRequestFailure(REMOTE_REJECTED);
            }
            if (entered.get()) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
            throw ReviewRequestFailure.sanitized(failure);
        }
        if (!entered.get() || terminal.test(result)) {
            try {
                finish(permit, entered.get());
            } catch (RuntimeException release) {
                // A publication may already be settled. Do not let a receipt lookup hide the held permit.
                throw new ReviewRequestFailure(permit.next() == null ? HUMAN_INTERVENTION_REQUIRED : OUTCOME_UNKNOWN);
            }
        }
        return result;
    }

    private boolean claim(Permit permit) {
        var branch = permit.branch();
        int inserted = jdbc.update("""
                INSERT INTO managed_review_branch_operations
                    (kind, operation_id, fence, repository_id, branch_name, expected_head, next_head, actor_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, permit.kind(), permit.id(), permit.fence(), branch.repositoryId(), branch.name(), permit.head(), permit.next(), permit.actor());
        if (inserted == 0) {
            var existing = jdbc.query("""
                    SELECT 1 FROM managed_review_branch_operations
                    WHERE kind = ? AND operation_id = ? AND repository_id = ? AND branch_name = ?
                      AND expected_head = ? AND next_head = ? AND actor_id = ? AND state = 'ADVANCED'
                    """, (rs, row) -> 1, permit.kind(), permit.id(), branch.repositoryId(), branch.name(),
                    permit.head(), permit.next(), permit.actor());
            if (!existing.isEmpty()) return false;
            throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
        }
        var lastAdvance = jdbc.query("""
                SELECT next_head FROM managed_review_branch_operations
                WHERE repository_id = ? AND branch_name = ? AND state = 'ADVANCED'
                ORDER BY completion_order DESC LIMIT 1
                """, (rs, row) -> rs.getString(1), branch.repositoryId(), branch.name());
        if (!lastAdvance.isEmpty() && !Objects.equals(lastAdvance.getFirst(), permit.head())) {
            throw new ReviewRequestFailure(STALE_HEAD);
        }
        return true;
    }

    private void finish(Permit permit, boolean sent) {
        transaction(() -> {
            if (permit.next() != null && sent) {
                changed(jdbc.update("""
                        UPDATE managed_review_branch_operations
                        SET state = 'ADVANCED', completed_at = clock_timestamp(),
                            completion_order = nextval('managed_review_branch_completion_order')
                        WHERE kind = ? AND operation_id = ? AND fence = ? AND state = 'IN_FLIGHT'
                        """, permit.kind(), permit.id(), permit.fence()));
            } else {
                delete(permit, sent ? "IN_FLIGHT" : "PREPARING");
            }
            return null;
        });
    }

    private void release(Permit permit, String state) {
        transaction(() -> {
            delete(permit, state);
            return null;
        });
    }

    private void recordAdvanceRejection(Permit permit) {
        transaction(() -> {
            changed(jdbc.update("""
                    UPDATE managed_review_branch_operations SET advance_rejected_at = clock_timestamp()
                    WHERE kind = 'ADVANCE' AND operation_id = ? AND fence = ? AND state = 'IN_FLIGHT'
                    """, permit.id(), permit.fence()));
            return null;
        });
    }

    private void delete(Permit permit, String state) {
        changed(jdbc.update("""
                DELETE FROM managed_review_branch_operations
                WHERE kind = ? AND operation_id = ? AND fence = ? AND state = ?
                """, permit.kind(), permit.id(), permit.fence(), state));
    }

    private void changed(int count) {
        if (count != 1) throw new ReviewRequestFailure(OUTCOME_UNKNOWN);
    }

    private <T> T transaction(Supplier<T> action) {
        return transactions.execute(status -> {
            PostgresDeadlines.apply(jdbc, DEADLINE);
            return action.get();
        });
    }

    private record Permit(ManagedReviewBranch branch, UUID id, String kind, String head, String next, Long actor,
                          UUID fence) {
        private Permit(ManagedReviewBranch branch, UUID id, String kind, String head, String next, Long actor) {
            this(branch, id, kind, head, next, actor, UUID.randomUUID());
        }
    }

    private record Recorded(String state, UUID fence) {}
}
