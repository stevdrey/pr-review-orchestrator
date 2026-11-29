package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;

/** Trusted deployment integration. Both checks must be bounded and fail closed. */
public interface DeepReviewAuthority {
    /**
     * Verify actor, completeness and provenance of the diff, and approval to send this exact,
     * secret-free input to the scoped billing project. Verify model entitlement and configured pricing.
     */
    void requireApproved(DeepReview.Input input, ProviderUsage.Attribution attribution);

    /**
     * Read authoritative PR state using scoped GitHub credentials. Return the observed identities
     * and revision independently of the input bundle. Throw a sanitized failure on unavailability.
     */
    Revision current(PullRequestId pr);

    record Revision(PullRequestId pr, String baseSha, String headSha, boolean open, boolean draft) {}
}
