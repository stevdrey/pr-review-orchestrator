package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import java.util.function.Function;

public interface FindingPublicationStore {
    /** Commit a one-shot permit before the effect. Supply a final guard to run immediately before the POST. */
    Receipt publish(DeepReview.Input input, DeepReview.Result result, Runnable authorize,
            Function<Runnable, Receipt> effect);
}
