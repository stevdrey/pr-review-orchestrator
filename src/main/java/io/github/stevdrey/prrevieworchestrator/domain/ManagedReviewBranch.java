package io.github.stevdrey.prrevieworchestrator.domain;

import java.util.Objects;
import java.util.UUID;

/** One pre-provisioned review branch, keyed by GitHub repository ID and exact ref. */
public record ManagedReviewBranch(long repositoryId, String name) {
    public ManagedReviewBranch {
        if (repositoryId <= 0 || name == null || !name.matches("review/[A-Za-z0-9][A-Za-z0-9_-]{0,79}")) {
            throw new IllegalArgumentException("An exact managed review branch is required");
        }
    }

    public String ref() {
        return "refs/heads/" + name;
    }

    public record Advance(UUID id, long actorId, String expectedHead, String nextHead) {
        public Advance {
            Objects.requireNonNull(id);
            CommitSha.require(expectedHead);
            CommitSha.require(nextHead);
            if (actorId <= 0 || expectedHead.equals(nextHead)) throw new IllegalArgumentException("Invalid branch advance");
        }
    }
}
