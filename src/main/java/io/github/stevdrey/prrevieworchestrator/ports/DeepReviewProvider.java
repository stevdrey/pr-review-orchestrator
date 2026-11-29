package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;

/** Internal entry point. Results are advisory and bound to the exact supplied PR revision. */
public interface DeepReviewProvider {
    DeepReview.Result review(DeepReview.Input input);
}
