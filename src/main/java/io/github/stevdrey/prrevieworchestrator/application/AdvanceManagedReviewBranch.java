package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch.Advance;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchGate;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Internal, explicitly approved fast-forward of the configured review branch. */
public final class AdvanceManagedReviewBranch {
    private final ManagedReviewBranch branch;
    private final long writerAppId;
    private final RepositoryScope writerScope;
    private final RepositoryAuthorization repositories;
    private final ManagedBranchAuthority authority;
    private final ManagedBranchGate gate;
    private final BiConsumer<Advance, Runnable> writer;
    private final Consumer<Advance> confirmApplied;

    public AdvanceManagedReviewBranch(ManagedReviewBranch branch, long writerAppId, RepositoryScope writerScope,
            RepositoryAuthorization repositories, ManagedBranchAuthority authority, ManagedBranchGate gate,
            BiConsumer<Advance, Runnable> writer, Consumer<Advance> confirmApplied) {
        if (writerScope.repositoryId() != branch.repositoryId() || writerAppId <= 0) {
            throw new IllegalArgumentException("The writer must be scoped to the managed branch repository");
        }
        this.branch = branch;
        this.writerAppId = writerAppId;
        this.writerScope = writerScope;
        this.repositories = repositories;
        this.authority = authority;
        this.gate = gate;
        this.writer = writer;
        this.confirmApplied = confirmApplied;
    }

    /** An approved recovery observes an already-applied fast-forward without sending another update. */
    public boolean confirm(Advance command) {
        try {
            requireApproved(command);
            return gate.confirmAdvance(branch, command, () -> confirmApplied.accept(command));
        } catch (RuntimeException failure) {
            throw ReviewRequestFailure.sanitized(failure);
        }
    }

    public boolean advance(Advance command) {
        try {
            requireApproved(command);
            return gate.advance(branch, command, send -> writer.accept(command, () -> {
                requireApproved(command);
                send.run();
            }));
        } catch (RuntimeException failure) {
            throw ReviewRequestFailure.sanitized(failure);
        }
    }

    private void requireApproved(Advance command) {
        repositories.requireAuthorized(writerScope);
        authority.requireAdvanceApproved(branch, command);
        authority.requireExclusiveWriter(branch, writerAppId);
    }
}
