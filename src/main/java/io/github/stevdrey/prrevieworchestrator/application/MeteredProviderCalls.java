package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Attempt;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Failure;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Reason;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Report;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Usage;
import io.github.stevdrey.prrevieworchestrator.ports.ProviderBudget;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** One bounded provider call per durable permit. Adapters own capability, authorization and SHA checks. */
public final class MeteredProviderCalls {
    private final ProviderBudget budget;

    public MeteredProviderCalls(ProviderBudget budget) {
        this.budget = Objects.requireNonNull(budget);
    }

    /** Returns the terminal report, or empty for a replay. An uncertain result requires reconciliation. */
    public Optional<Report> dispatch(Attempt attempt, Supplier<Report> call) {
        Objects.requireNonNull(call);
        if (!budget.reserveForDispatch(attempt)) return Optional.empty();

        Report report;
        try {
            report = Objects.requireNonNull(call.get());
        } catch (RuntimeException failure) {
            // Redact provider exceptions. If the observation cannot commit, the original hold survives.
            try {
                budget.reconcile(attempt, new Report(UUID.randomUUID(), Outcome.UNKNOWN, Reason.ADAPTER_ERROR,
                        new Usage(null, null, null)));
            } catch (RuntimeException ignored) {
                // No further action can safely release the hold.
            }
            throw new Failure(Failure.Code.OUTCOME_UNKNOWN);
        }
        try {
            budget.reconcile(attempt, report);
        } catch (RuntimeException failure) {
            // A provider effect may have happened even if recording its report failed.
            throw new Failure(Failure.Code.OUTCOME_UNKNOWN);
        }
        if (report.outcome() == Outcome.UNKNOWN) throw new Failure(Failure.Code.OUTCOME_UNKNOWN);
        return Optional.of(report);
    }
}
