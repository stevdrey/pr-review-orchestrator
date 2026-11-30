package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import java.util.Optional;
import java.util.function.Function;

public interface FindingPublicationStore {
    /** Read a retained receipt for this revision without reserving or releasing a write permit. */
    Optional<Receipt> settledReceipt(DeepReview.Input input, DeepReview.Result result, Runnable authorize);

    /** Commit a one-shot permit before the effect. Supply a final guard to run immediately before the POST. */
    Receipt publish(DeepReview.Input input, DeepReview.Result result, Runnable authorize,
            Function<Runnable, Receipt> effect);
}
