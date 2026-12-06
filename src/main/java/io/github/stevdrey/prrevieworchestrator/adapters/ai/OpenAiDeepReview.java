package io.github.stevdrey.prrevieworchestrator.adapters.ai;

import static io.github.stevdrey.prrevieworchestrator.domain.DeepReview.Status.*;

import io.github.stevdrey.prrevieworchestrator.application.MeteredProviderCalls;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Failure;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Reason;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.SettlementFailure;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Usage;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewProvider;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewRequests;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class OpenAiDeepReview implements DeepReviewProvider {
    private static final String PROVIDER = "openai";
    private static final Duration REVISION_TIMEOUT = Duration.ofSeconds(5);
    private final OpenAiResponses responses;
    private final OpenAiReviewPricing pricing;
    private final String billingAccount;
    private final DeepReviewRequests requests;
    private final MeteredProviderCalls metering;
    private final RepositoryAuthorization authorization;
    private final DeepReviewAuthority authority;
    private final RepositoryReviewGuidance guidanceLoader;

    OpenAiDeepReview(OpenAiResponses responses, OpenAiReviewPricing pricing, String billingAccount,
            DeepReviewRequests requests, MeteredProviderCalls metering, RepositoryAuthorization authorization,
            DeepReviewAuthority authority, ReviewGuidanceSource guidanceSource) {
        if (billingAccount == null || !billingAccount.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) {
            throw new IllegalArgumentException("An OpenAI billing account label is required");
        }
        this.responses = responses;
        this.pricing = pricing;
        this.billingAccount = billingAccount;
        this.requests = requests;
        this.metering = metering;
        this.authorization = authorization;
        this.authority = authority;
        this.guidanceLoader = new RepositoryReviewGuidance(guidanceSource, responses.redaction());
    }

    @Override
    public DeepReview.Result review(DeepReview.Input input) {
        var attribution = new ProviderUsage.Attribution(input.pr(), input.headSha(), PROVIDER,
                OpenAiReviewPricing.MODEL, billingAccount, pricing.effectiveDate());
        Runnable authorize = () -> authorization.requireAuthorized(input.pr().scope());
        authorize.run();
        // Verify consent on duplicate attempts too. No payload preparation occurs before approval.
        authority.requireApproved(input, attribution);
        var replay = replay(input, attribution, authorize);
        if (replay.isPresent()) return replay.get();

        ReviewGuidance guidance;
        OpenAiResponses.Prepared prepared;
        try {
            guidance = guidanceLoader.load(input);
            authority.requireGuidanceApproved(input, guidance, attribution);
            prepared = prepare(input, guidance);
        } catch (ReviewRequestFailure failure) {
            // Another caller may have obtained the one-shot permit while this caller was loading guidance.
            return replay(input, attribution, authorize).orElseThrow(() -> failure);
        }
        Runnable approve = () -> {
            authority.requireApproved(input, attribution);
            authority.requireGuidanceApproved(input, guidance, attribution);
        };
        var provenance = guidance.provenance();
        UUID id = requests.reserveDeepReview(input, authorize, () -> requireCurrent(input));
        var attempt = attempt(id, attribution);

        var observation = new AtomicReference<OpenAiResponses.Observation>();
        boolean replayed;
        try {
            var dispatch = metering.dispatchWithOutcome(attempt,
                    () -> observe(input, prepared, id, provenance, authorize, approve, observation));
            replayed = dispatch.report().isEmpty();
        } catch (Failure failure) {
            if (failure instanceof SettlementFailure || failure.code() != Failure.Code.OUTCOME_UNKNOWN) throw failure;
            var observed = observation.get();
            if (observed != null && observed.outcome() != Outcome.UNKNOWN) throw failure;
            replayed = observed == null;
        }
        if (replayed) {
            // A concurrent winner may have recorded provenance after our initial lookup.
            return replay(input, attribution, authorize).filter(result -> id.equals(result.requestId()))
                    .orElseThrow(() -> new Failure(Failure.Code.OUTCOME_UNKNOWN));
        }
        var observed = observation.get();
        return result(input, id, observed.status(), observed.responseId(), observed.findings());
    }

    private OpenAiResponses.Prepared prepare(DeepReview.Input input, ReviewGuidance guidance) {
        try {
            return responses.prepare(input, guidance);
        } catch (IllegalArgumentException unusable) {
            throw new ReviewRequestFailure(ReviewRequestFailure.Code.HUMAN_INTERVENTION_REQUIRED);
        }
    }

    private Optional<DeepReview.Result> replay(DeepReview.Input input, ProviderUsage.Attribution attribution,
            Runnable authorize) {
        var request = requests.findMeteredDeepReview(input, authorize);
        if (request.isEmpty()) return Optional.empty();
        UUID id = request.get();
        Outcome outcome = metering.replayOutcome(attempt(id, attribution));
        // A terminal observation can become visible after the first read. The send claim commits
        // provenance before settlement, so validate the request again after reading the outcome.
        if (requests.findMeteredDeepReview(input, authorize).filter(id::equals).isEmpty()) {
            throw new Failure(Failure.Code.OUTCOME_UNKNOWN);
        }
        return Optional.of(replayResult(input, id, outcome));
    }

    private DeepReview.Result replayResult(DeepReview.Input input, UUID id, Outcome outcome) {
        return result(input, id, outcome == Outcome.NOT_SENT ? GUARD_DENIED : DUPLICATE, null, List.of());
    }

    private ProviderUsage.Attempt attempt(UUID id, ProviderUsage.Attribution attribution) {
        var maxOutput = responses.maxOutputTokens();
        return new ProviderUsage.Attempt(id, 1, attribution,
                OpenAiReviewPricing.MAX_INPUT_TOKENS + maxOutput, pricing.maximumCost(maxOutput));
    }

    private ProviderUsage.Report observe(DeepReview.Input input, OpenAiResponses.Prepared prepared, UUID id,
            ReviewGuidance.Provenance provenance, Runnable authorize, Runnable approve,
            AtomicReference<OpenAiResponses.Observation> observation) {
        var sending = new AtomicBoolean();
        try {
            requests.sendDeepReview(input, id, provenance, authorize, responses.timeout().plus(REVISION_TIMEOUT), policy -> {
                approve.run();
                requireCurrent(input);
                policy.run(); // Recheck time-dependent rules just before sending.
                sending.set(true);
                observation.set(responses.send(prepared, id));
                if (observation.get().status() == COMPLETED) requireCurrent(input);
            });
        } catch (RuntimeException failure) {
            boolean stale = failure instanceof ReviewRequestFailure known
                    && known.code() == ReviewRequestFailure.Code.STALE_HEAD;
            var original = observation.get();
            // After a send, keep the provider's status; an unfenced completion is UNCONFIRMED.
            var status = stale ? STALE : original == null ? GUARD_DENIED
                    : original.status() == COMPLETED ? UNCONFIRMED : original.status();
            if (original == null && !sending.get()) {
                observation.set(new OpenAiResponses.Observation(status, null, List.of(),
                        new Usage(null, null, null), Outcome.NOT_SENT, Reason.GUARD_DENIED));
            } else if (original != null) {
                observation.set(new OpenAiResponses.Observation(status, original.responseId(), List.of(),
                        original.usage(), original.outcome(), original.reason()));
            } else {
                // The POST may have happened, so the hold must stay in the ledger.
                observation.set(new OpenAiResponses.Observation(PROVIDER_ERROR, null, List.of(),
                        new Usage(null, null, null), Outcome.UNKNOWN, Reason.ADAPTER_ERROR));
            }
        }
        return observation.get().report();
    }

    private void requireCurrent(DeepReview.Input input) {
        var revision = authority.current(input.pr(), REVISION_TIMEOUT);
        if (revision == null || !input.pr().equals(revision.pr()) || !revision.open() || revision.draft()) {
            throw new ReviewRequestFailure(ReviewRequestFailure.Code.PR_NOT_READY);
        }
        if (!input.baseSha().equals(revision.baseSha()) || !input.headSha().equals(revision.headSha())) {
            throw new ReviewRequestFailure(ReviewRequestFailure.Code.STALE_HEAD);
        }
    }

    private DeepReview.Result result(DeepReview.Input input, UUID id, DeepReview.Status status, String responseId,
            List<DeepReview.Finding> findings) {
        return new DeepReview.Result(id, input.pr(), input.baseSha(), input.headSha(), input.expectedVersion(),
                input.headEpoch(), PROVIDER,
                OpenAiReviewPricing.MODEL, responseId, status, findings);
    }
}
