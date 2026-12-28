package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Action;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestReview;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Authenticated owner decisions and their audit history. No viewer or MCP authority is implied. */
public interface OwnerControlStore {
    record Login(long actor, String digest) {
        @Override public String toString() { return "Owner login [REDACTED]"; }
    }

    record Approval(UUID id, Instant until) {}
    record ReviewSwitch(UUID id, boolean stopped) {}
    record Finding(UUID id, UUID snapshot, String kind, String severity, String status) {}
    record Entry(UUID command, Instant when, long actor, int number, String head, long version,
            Action action, UUID target, String reason, Outcome outcome) {
        @Override public String toString() { return "Owner action " + command; }
    }
    record View(PullRequestReview review, Instant expires, ReviewSwitch reviews, boolean policyHeld,
            Approval approval, List<Finding> findings, UUID next, List<Entry> history) {}

    View read(Login login, PullRequestId pr, UUID after);

    /** Authenticate before a remote read. Resolve retries and stale local requests without network access. */
    Optional<Outcome> preflight(Login login, PullRequestId pr, OwnerCommand command);

    /** Repeat authorization and validate local state under lock. Commit the outcome with its effects. */
    Outcome decide(Login login, PullRequestId pr, OwnerCommand command, Optional<Head> observed);
}
