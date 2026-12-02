package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;

/** Trusted deployment boundary, separate from approval to send a diff to a review provider. */
@FunctionalInterface
public interface FindingPublicationAuthority {
    /**
     * Authenticate the actor and verify live approval to publish this exact result to this PR.
     * Verify provider result provenance and the input diff's completeness and origin. Review the exact
     * findings for sensitive data and actionable content. This check must be bounded, fail closed
     * and never expose the input, finding text or credentials in diagnostics.
     */
    void requireApproved(DeepReview.Input input, DeepReview.Result result);
}
