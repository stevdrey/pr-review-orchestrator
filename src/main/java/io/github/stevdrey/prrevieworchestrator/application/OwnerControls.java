package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.FixCorrelation.Head;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore.Login;
import io.github.stevdrey.prrevieworchestrator.ports.PullRequestHead;
import java.util.Optional;
import java.util.UUID;

public final class OwnerControls {
    private final OwnerControlStore store;
    private final PullRequestHead heads;

    public OwnerControls(OwnerControlStore store, PullRequestHead heads) {
        this.store = store;
        this.heads = heads;
    }

    public OwnerControlStore.View read(Login login, PullRequestId pr, UUID after) {
        return store.read(login, pr, after);
    }

    public Outcome submit(Login login, PullRequestId pr, OwnerCommand command) {
        if (!command.intent().action().needsRemoteHead()) return store.decide(login, pr, command, Optional.empty());
        var known = store.preflight(login, pr, command);
        if (known.isPresent()) return known.get();
        // No database locks or open transaction during the remote read.
        return store.decide(login, pr, command, observe(pr));
    }

    private Optional<Head> observe(PullRequestId pr) {
        try {
            return Optional.ofNullable(heads.current(pr));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }
}
