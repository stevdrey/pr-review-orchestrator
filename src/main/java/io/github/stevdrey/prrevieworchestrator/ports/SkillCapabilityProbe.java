package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Capabilities;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Target;

/** Read-only negotiation for the configured account and runtime. No uploads or skill execution. */
public interface SkillCapabilityProbe {
    /**
     * Advertise only verified modes. Hosted references require explicit version pinning. Isolation
     * includes credential separation and filesystem/network restrictions. Unknown capability evidence
     * fails with CAPABILITY_UNVERIFIED. An unsupported runtime returns no modes.
     */
    Capabilities probe(RepositoryScope scope, Target target);
}
