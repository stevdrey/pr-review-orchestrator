package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

public interface ManagedBranchGate {
    /**
     * Call the supplied action once just before an external mutation. A false completion predicate
     * retains the exclusion when a mutation may have started. Use an explicit retry after contention.
     */
    <T> T publish(ManagedReviewBranch branch, UUID request, String expectedHead,
            Function<Runnable, T> operation, Predicate<T> terminal);

    /** Returns false for a replay of the same confirmed command. */
    boolean advance(ManagedReviewBranch branch, ManagedReviewBranch.Advance command,
            java.util.function.Consumer<Runnable> operation);

    /** Resolve an ambiguous advance only after positive remote evidence that the new head is installed. */
    boolean confirmAdvance(ManagedReviewBranch branch, ManagedReviewBranch.Advance command, Runnable verifyApplied);
}
