package io.github.stevdrey.prrevieworchestrator.domain;

import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.HostedReference;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Mode;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.RepositoryBase;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Target;
import io.github.stevdrey.prrevieworchestrator.domain.SkillFailure.Code;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** A compatible revision for one review. This conveys neither dispatch authority nor evidence of execution. */
public record ResolvedSkill(Review review, ReviewSkill skill, Mode mode, Capabilities capabilities) {
    public record Review(PullRequestId pr, String baseSha, String headSha) {
        public Review {
            Objects.requireNonNull(pr);
            CommitSha.require(baseSha);
            CommitSha.require(headSha);
            if (baseSha.equals(headSha)) throw new IllegalArgumentException("Expected distinct review revisions");
        }

        void requireOrigin(ReviewSkill skill) {
            if (skill.source() instanceof RepositoryBase repo
                    && (!pr.scope().equals(repo.scope()) || !baseSha.equals(repo.baseSha()))) {
                throw new SkillFailure(Code.SOURCE_DENIED);
            }
        }
    }

    /** Positive probe evidence for one deployment binding. An empty mode set provides no support. */
    public record Capabilities(RepositoryScope scope, Target target, Set<Mode> supported, boolean isolated) {
        public Capabilities {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(target);
            supported = Set.copyOf(supported);
        }
    }

    public ResolvedSkill {
        Objects.requireNonNull(review);
        Objects.requireNonNull(skill);
        Objects.requireNonNull(mode);
        review.requireOrigin(skill);
        if (!skill.modes().contains(mode)) throw new SkillFailure(Code.MODE_DENIED);
        if (capabilities == null || !review.pr().scope().equals(capabilities.scope())) {
            throw new SkillFailure(Code.CAPABILITY_UNVERIFIED);
        }
        if (!capabilities.supported().contains(mode) || mode != Mode.ADVISORY_TEXT && !capabilities.isolated()) {
            throw new SkillFailure(Code.UNSUPPORTED_CAPABILITY);
        }
        if (mode == Mode.HOSTED_REFERENCE && !skill.mappings().containsKey(capabilities.target())) {
            throw new SkillFailure(Code.MAPPING_MISSING);
        }
    }

    public Optional<HostedReference> hostedReference() {
        return mode == Mode.HOSTED_REFERENCE
                ? Optional.of(skill.mappings().get(capabilities.target())) : Optional.empty();
    }
}
