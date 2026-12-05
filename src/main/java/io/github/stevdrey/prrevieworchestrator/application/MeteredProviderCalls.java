package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Attempt;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Failure;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Reason;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Report;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.SettlementFailure;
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

    /**
     * Returns the terminal report, or empty for a replay of a settled attempt. A replay of an attempt
     * without a terminal report fails with OUTCOME_UNKNOWN so the caller reconciles it. A settlement
     * failure carries the original observation for reconciliation through the budget port.
     */
    public Optional<Report> dispatch(Attempt attempt, Supplier<Report> call) {
        return dispatchWithOutcome(attempt, call).report();
    }

    /** The report is empty on replay, but the exact attempt's settled outcome still applies. */
    public record Dispatch(Outcome outcome, Optional<Report> report) {}

    /** Read a previously admitted attempt without obtaining a permit or changing its usage. */
    public Outcome replayOutcome(Attempt attempt) {
        return budget.outcome(attempt).filter(Outcome::terminal)
                .orElseThrow(() -> new Failure(Failure.Code.OUTCOME_UNKNOWN));
    }

    public Dispatch dispatchWithOutcome(Attempt attempt, Supplier<Report> call) {
        Objects.requireNonNull(call);
        if (!budget.reserveForDispatch(attempt)) {
            return new Dispatch(replayOutcome(attempt), Optional.empty());
        }

        Report report;
        Error fatal = null;
        try {
            report = Objects.requireNonNull(call.get());
        } catch (RuntimeException failure) {
            // Treat the provider effect as uncertain and keep raw provider diagnostics out of the ledger.
            report = unknown();
        } catch (Error failure) {
            // Record the uncertain effect before propagating the fatal error.
            fatal = failure;
            report = unknown();
        }
        try {
            budget.reconcile(attempt, report);
        } catch (RuntimeException failure) {
            var code = failure instanceof Failure known ? known.code() : Failure.Code.STORE_UNAVAILABLE;
            var settlement = new SettlementFailure(attempt, report, code);
            if (fatal != null) settlement.addSuppressed(fatal);
            throw settlement;
        }
        if (fatal != null) throw fatal;
        if (report.outcome() == Outcome.UNKNOWN) throw new Failure(Failure.Code.OUTCOME_UNKNOWN);
        return new Dispatch(report.outcome(), Optional.of(report));
    }

    private static Report unknown() {
        return new Report(UUID.randomUUID(), Outcome.UNKNOWN, Reason.ADAPTER_ERROR, new Usage(null, null, null));
    }
}
