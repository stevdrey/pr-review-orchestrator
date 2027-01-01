package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Review;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Source;
import io.github.stevdrey.prrevieworchestrator.domain.SkillCatalog;

/** Operator-controlled source registrations and read-only, authorized discovery. See ADR 0017. */
public interface SkillRegistry {
    /**
     * Atomically register an approved source in this scope. Replaying the same registration is a no-op.
     * Reject foreign repository origins and unapproved sources with SOURCE_DENIED.
     */
    void register(RepositoryScope scope, Source source);

    /**
     * Return a complete snapshot for the exact review, using only active registrations in its scope.
     * Verify immutable version, origin and full artifact digest before returning metadata. Repository
     * discovery must reuse ReviewGuidanceSource at the destination base. Never return a partial catalog
     * on missing evidence. Preserve authorization failures and sanitize source errors as SkillFailure.
     */
    SkillCatalog discover(Review review);
}
