package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import java.time.Duration;

/** Trusted deployment integration. Both checks must be bounded and fail closed. */
public interface DeepReviewAuthority {
    /**
     * Verify actor, completeness and provenance of the diff, and approval to send this exact,
     * secret-free input to the scoped billing project. Verify model entitlement and configured pricing.
     */
    void requireApproved(DeepReview.Input input, ProviderUsage.Attribution attribution);

    /**
     * Verify approval for these exact sanitized excerpts and their source commit, scoped to the
     * same input and billing project. Existing integrations deny repository guidance by default.
     */
    default void requireGuidanceApproved(DeepReview.Input input, ReviewGuidance guidance,
            ProviderUsage.Attribution attribution) {
        if (!guidance.excerpts().isEmpty()) {
            throw new ReviewRequestFailure(ReviewRequestFailure.Code.POLICY_DENIED);
        }
    }

    /**
     * Read authoritative PR state using scoped GitHub credentials. Return the observed identities
     * and revision independently of the input bundle. Apply the supplied timeout to the complete
     * read, including transport body consumption, and throw a sanitized failure on unavailability.
     */
    Revision current(PullRequestId pr, Duration timeout);

    record Revision(PullRequestId pr, String baseSha, String headSha, boolean open, boolean draft) {}
}
