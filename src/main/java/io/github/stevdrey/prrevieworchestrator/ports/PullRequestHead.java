package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;

/** Authenticated, bounded observation of the current PR. No supplied SHA or stored fallback. */
@FunctionalInterface
public interface PullRequestHead {
    Head current(PullRequestId pr);
}
