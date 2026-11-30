package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch.Advance;

/** Privileged deployment integration for a pre-provisioned branch. All checks are bounded and fail closed. */
public interface ManagedBranchAuthority {
    /**
     * Verify the effective GitHub rules for this exact branch. Creation, updates and deletion must be
     * restricted, with the dedicated writer App as the only bypass actor. Rule administrators are trusted
     * to coordinate changes with deployment shutdown and reconciliation.
     */
    void requireExclusiveWriter(ManagedReviewBranch branch, long writerAppId);

    /** Authenticate the actor and authorize this exact command, branch and commit pair. */
    void requireAdvanceApproved(ManagedReviewBranch branch, Advance command);
}
