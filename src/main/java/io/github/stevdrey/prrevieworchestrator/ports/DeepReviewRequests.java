package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

public interface DeepReviewRequests {
    /** Find an already metered request for this actor and visit without reserving a new attempt. */
    Optional<UUID> findMeteredDeepReview(DeepReview.Input input, Runnable authorize);

    /** Verify the authoritative revision under the PR lock before committing an iteration-limit pause. */
    UUID reserveDeepReview(DeepReview.Input input, Runnable authorize, Runnable requireCurrentBeforePause);

    /**
     * Run after the metering permit has committed. Commit the guidance provenance with the request
     * claim before running the effect. Invoke the supplied guard immediately before
     * the POST. The effect window includes the bounded POST and any subsequent remote reads.
     */
    void sendDeepReview(DeepReview.Input input, UUID id, ReviewGuidance.Provenance guidance,
            Runnable authorize, Duration effectWindow, Consumer<Runnable> effect);
}
