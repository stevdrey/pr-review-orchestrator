package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Attempt;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.ProviderUsage.Report;
import java.util.Optional;

/** Internal accounting port for provider adapters with verified pricing, limits and usage attribution. */
public interface ProviderBudget {
    /** Commits the charge hold and consumes its one-shot permit. False means a replay, with no permission to send. */
    boolean reserveForDispatch(Attempt attempt);

    /** Records authenticated cumulative observations, including partial usage and late reconciliation. */
    void reconcile(Attempt attempt, Report report);

    /** Stored outcome of an admitted attempt. Empty means reserved without any recorded report. */
    Optional<Outcome> outcome(Attempt attempt);
}
