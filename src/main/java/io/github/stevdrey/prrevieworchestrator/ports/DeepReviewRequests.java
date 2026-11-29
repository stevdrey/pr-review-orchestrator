package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import java.util.UUID;
import java.util.function.Consumer;

public interface DeepReviewRequests {
    UUID reserveDeepReview(DeepReview.Input input, Runnable authorize);

    /** Run under the final local policy fence after the metering permit has committed. */
    void sendDeepReview(DeepReview.Input input, UUID id, Runnable authorize, Consumer<Runnable> effect);
}
