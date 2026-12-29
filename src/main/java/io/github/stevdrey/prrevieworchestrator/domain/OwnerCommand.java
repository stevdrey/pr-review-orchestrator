package io.github.stevdrey.prrevieworchestrator.domain;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Closed set of local decisions. The authenticated grant supplies the actor. */
public record OwnerCommand(Intent intent, String reason) {
    public enum Action {
        PAUSE, APPROVE_RESUME, RESUME, CANCEL_APPROVAL, ACKNOWLEDGE, DISMISS, STOP_REVIEWS, RESTORE_REVIEWS;

        public boolean needsRemoteHead() {
            return switch (this) {
                case PAUSE, STOP_REVIEWS, RESTORE_REVIEWS, CANCEL_APPROVAL -> false;
                case APPROVE_RESUME, RESUME, ACKNOWLEDGE, DISMISS -> true;
            };
        }

        public boolean changesSwitch() {
            return this == STOP_REVIEWS || this == RESTORE_REVIEWS;
        }
    }

    public enum Outcome {
        APPLIED, STALE_HEAD, STALE_VERSION, STALE_TARGET, GUARD_REJECTED, HEAD_UNAVAILABLE
    }

    /** Target is a stable finding, a resume approval or the previously observed repository switch. */
    public record Intent(UUID id, String head, long version, Action action, UUID target, UUID snapshot) {
        public Intent {
            Objects.requireNonNull(id);
            Objects.requireNonNull(action);
            CommitSha.require(head);
            boolean valid = switch (action) {
                case ACKNOWLEDGE, DISMISS -> target != null && snapshot != null;
                case RESUME, CANCEL_APPROVAL, RESTORE_REVIEWS -> target != null && snapshot == null;
                case STOP_REVIEWS -> snapshot == null;
                case APPROVE_RESUME, PAUSE -> target == null && snapshot == null;
            };
            if (!valid || version < 0 || version == Long.MAX_VALUE) throw new IllegalArgumentException();
        }
    }

    public OwnerCommand {
        Objects.requireNonNull(intent);
        if (reason == null || reason.isBlank() || reason.length() > 240
                || reason.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)
                || reason.codePoints().allMatch(Character::isSpaceChar)) throw new IllegalArgumentException();
    }

    public Optional<Outcome> remoteRejection(PullRequestId pr, Optional<FixCorrelation.Head> observation) {
        if (!intent.action().needsRemoteHead()) return Optional.empty();
        if (observation.isEmpty() || !pr.equals(observation.get().pr())) return Optional.of(Outcome.HEAD_UNAVAILABLE);
        var head = observation.get();
        if (!intent.head().equals(head.sha())) return Optional.of(Outcome.STALE_HEAD);
        if (!head.open() || head.draft()) return Optional.of(Outcome.GUARD_REJECTED);
        return Optional.empty();
    }

    @Override public String toString() { return "Owner command " + intent.id(); }
}
