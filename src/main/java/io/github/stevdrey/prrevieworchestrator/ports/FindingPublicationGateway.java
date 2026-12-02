package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Item;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import java.util.List;
import java.util.UUID;

@FunctionalInterface
public interface FindingPublicationGateway {
    Receipt publish(UUID requestId, DeepReview.Input input, List<Item> findings, Runnable beforeSend);
}
