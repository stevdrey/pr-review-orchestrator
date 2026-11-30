package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;

public interface DeepReviewRequests {
    /** Verify the authoritative revision under the PR lock before committing an iteration-limit pause. */
    UUID reserveDeepReview(DeepReview.Input input, Runnable authorize, Runnable requireCurrentBeforePause);

    /**
     * Run after the metering permit has committed. Invoke the supplied guard immediately before
     * the POST. The effect window includes the bounded POST and any subsequent remote reads.
     */
    void sendDeepReview(DeepReview.Input input, UUID id, Runnable authorize, Duration effectWindow, Consumer<Runnable> effect);
}
