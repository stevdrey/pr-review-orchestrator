package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.CleanupUnconfirmed;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationUnavailable;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationGateway;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationStore;

import static io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Status.EMPTY;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.ACTOR_DENIED;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.HUMAN_INTERVENTION_REQUIRED;

/** Internal, explicitly authorized entry point. Webhook handlers do not call it. */
public final class PublishReviewFindings {
    private final RepositoryAuthorization repositories;
    private final FindingPublicationAuthority authority;
    private final FindingPublicationStore store;
    private final FindingPublicationGateway gateway;

    public PublishReviewFindings(RepositoryAuthorization repositories, FindingPublicationAuthority authority,
            FindingPublicationStore store, FindingPublicationGateway gateway) {
        this.repositories = repositories;
        this.authority = authority;
        this.store = store;
        this.gateway = gateway;
    }

    public Receipt publish(DeepReview.Input input, DeepReview.Result result) {
        var items = FindingPublication.validate(input, result);
        requireApproved(input, result);
        if (items.isEmpty()) return new Receipt(EMPTY, null);
        try {
            return store.publish(input, result, () -> repositories.requireAuthorized(input.pr().scope()),
                    guard -> {
                        requireApproved(input, result);
                        return gateway.publish(result.requestId(), input, items, () -> {
                            requireApproved(input, result);
                            guard.run();
                        });
                    });
        } catch (CleanupUnconfirmed failure) {
            throw new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
        }
    }

    private void requireApproved(DeepReview.Input input, DeepReview.Result result) {
        repositories.requireAuthorized(input.pr().scope());
        try {
            authority.requireApproved(input, result);
        } catch (AuthorizationDenied | AuthorizationUnavailable | ReviewRequestFailure failure) {
            throw ReviewRequestFailure.sanitized(failure);
        } catch (RuntimeException failure) {
            throw new ReviewRequestFailure(ACTOR_DENIED);
        }
    }
}
