package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Receipt;
import io.github.stevdrey.prrevieworchestrator.domain.FindingPublication.Status;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationStore;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchGate;
import java.util.Optional;
import java.util.function.Function;

/** Composes the ref exclusion with the existing per-PR policy, receipt and deduplication boundary. */
public final class ManagedFindingPublication implements FindingPublicationStore {
    private final RepositoryScope publisher;
    private final ManagedReviewBranch branch;
    private final long writerAppId;
    private final ManagedBranchAuthority protection;
    private final ManagedBranchGate gate;
    private final FindingPublicationStore store;

    public ManagedFindingPublication(RepositoryScope publisher, ManagedReviewBranch branch, long writerAppId,
            ManagedBranchAuthority protection, ManagedBranchGate gate, FindingPublicationStore store) {
        if (publisher.repositoryId() != branch.repositoryId() || writerAppId <= 0) {
            throw new IllegalArgumentException("The publisher and writer must address the managed repository");
        }
        this.publisher = publisher;
        this.branch = branch;
        this.writerAppId = writerAppId;
        this.protection = protection;
        this.gate = gate;
        this.store = store;
    }

    @Override
    public Optional<Receipt> settledReceipt(DeepReview.Input input, DeepReview.Result result, Runnable authorize) {
        if (!publisher.equals(input.pr().scope())) {
            throw new ReviewRequestFailure(ReviewRequestFailure.Code.POLICY_DENIED);
        }
        return store.settledReceipt(input, result, authorize);
    }

    @Override
    public Receipt publish(DeepReview.Input input, DeepReview.Result result, Runnable authorize,
            Function<Runnable, Receipt> effect) {
        var saved = settledReceipt(input, result, authorize);
        if (saved.isPresent()) return saved.orElseThrow();
        try {
            return gate.publish(branch, result.requestId(), input.headSha(), branchSend ->
                    store.publish(input, result, authorize, reviewSend -> {
                        protection.requireExclusiveWriter(branch, writerAppId);
                        return effect.apply(() -> {
                            reviewSend.run();
                            branchSend.run();
                        });
                    }), receipt -> receipt.status() != Status.HEAD_UNCONFIRMED);
        } catch (ReviewRequestFailure failure) {
            // A competing attempt may have committed a receipt between the lookup and branch claim.
            if (failure.code() != ReviewRequestFailure.Code.OUTCOME_UNKNOWN
                    && failure.code() != ReviewRequestFailure.Code.STALE_HEAD) throw failure;
            return settledReceipt(input, result, authorize).orElseThrow(() -> failure);
        }
    }
}
