package io.github.stevdrey.prrevieworchestrator.domain;

import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.Severity;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** SHA-bound advisory results from an independent text review. */
public final class DeepReview {
    private DeepReview() {}

    public enum Side { LEFT, RIGHT }
    public enum Change { ADDED, REMOVED, CONTEXT }
    public enum Status {
        COMPLETED, DUPLICATE, STALE, GUARD_DENIED, REFUSED, INCOMPLETE, RATE_LIMITED,
        TIMED_OUT, PROVIDER_ERROR, INVALID_RESPONSE, USAGE_UNAVAILABLE, BOUND_EXCEEDED,
        /** The provider responded, but the result could not be fenced or committed. */
        UNCONFIRMED
    }

    public record Location(String path, Side side, int line) {
        public Location {
            if (path == null || path.isBlank() || path.length() > 1024
                    || path.codePoints().anyMatch(Character::isISOControl) || line <= 0) {
                throw new IllegalArgumentException("Invalid diff location");
            }
            Objects.requireNonNull(side);
        }
    }

    public record DiffLine(Location location, Change change, String text) {
        public DiffLine {
            Objects.requireNonNull(location);
            Objects.requireNonNull(change);
            Side expectedSide = change == Change.REMOVED ? Side.LEFT : Side.RIGHT;
            if (text == null || text.length() > 8192 || text.indexOf('\n') >= 0
                    || location.side() != expectedSide) {
                throw new IllegalArgumentException("Invalid diff line");
            }
        }
    }

    /** Construct only from authoritative, complete patches for the given base and head. */
    public record Input(PullRequestId pr, String baseSha, String headSha, long expectedVersion,
                        long headEpoch, long actorId, List<DiffLine> diff, String context) {
        public Input {
            Objects.requireNonNull(pr);
            CommitSha.require(baseSha);
            CommitSha.require(headSha);
            if (baseSha.equals(headSha) || expectedVersion < 0 || headEpoch < 0 || actorId <= 0 || diff == null || diff.isEmpty()
                    || diff.size() > 1500 || context == null || context.length() > 8000) {
                throw new IllegalArgumentException("Unusable review input");
            }
            diff = List.copyOf(diff);
            var lines = new HashSet<Location>();
            long bytes = size(context);
            boolean changed = false;
            for (var line : diff) {
                if (!lines.add(line.location())) throw new IllegalArgumentException("Duplicate diff location");
                bytes += size(line.text()) + size(line.location().path());
                changed |= line.change() != Change.CONTEXT;
            }
            if (bytes > 48_000 || !changed) throw new IllegalArgumentException("Unusable review input");
        }

        private static int size(String value) {
            return value.getBytes(StandardCharsets.UTF_8).length;
        }

        @Override public String toString() {
            return "DeepReview.Input[pr=" + pr + ", headSha=" + headSha + "]";
        }
    }

    /** A null location is a general finding backed by an excerpt from the submitted diff. */
    public record Finding(Severity severity, Location location, String summary, String evidence) {}

    public record Result(UUID requestId, PullRequestId pr, String baseSha, String headSha, long stateVersion,
                         long headEpoch, String provider, String model, String responseId, Status status,
                         List<Finding> findings) {
        public Result {
            findings = List.copyOf(findings);
            if (status != Status.COMPLETED && !findings.isEmpty()) {
                throw new IllegalArgumentException("Findings require a completed review");
            }
        }

        @Override public String toString() {
            return "DeepReview.Result[requestId=" + requestId + ", status=" + status + "]";
        }
    }
}
