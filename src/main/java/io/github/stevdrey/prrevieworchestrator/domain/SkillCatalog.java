package io.github.stevdrey.prrevieworchestrator.domain;

import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Capabilities;
import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Review;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.HostedReference;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Key;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Mode;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.RepositoryBase;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Target;
import io.github.stevdrey.prrevieworchestrator.domain.SkillFailure.Code;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A discovery snapshot. Multiple revisions may coexist, but a key has exactly one meaning. */
public record SkillCatalog(Review review, List<ReviewSkill> skills) {
    private record HostedVersion(Target target, HostedReference reference) {}

    public SkillCatalog {
        Objects.requireNonNull(review);
        skills = List.copyOf(skills);
        var seen = new HashMap<Key, ReviewSkill>();
        var files = new HashMap<String, String>();
        var hosted = new HashMap<HostedVersion, String>();
        for (var skill : skills) {
            review.requireOrigin(skill);
            var previous = seen.putIfAbsent(skill.key(), skill);
            if (previous != null) {
                throw new SkillFailure(previous.equals(skill) ? Code.DUPLICATE_SKILL : Code.VERSION_CONFLICT);
            }
            // Different catalog keys can still name the same base file or pinned remote artifact.
            if (skill.source() instanceof RepositoryBase) {
                pin(files, skill.key().id(), skill.sha256());
            }
            skill.mappings().forEach((target, reference) ->
                    pin(hosted, new HostedVersion(target, reference), skill.sha256()));
        }
    }

    private static <T> void pin(Map<T, String> digests, T source, String digest) {
        var previous = digests.putIfAbsent(source, digest);
        if (previous != null && !previous.equals(digest)) throw new SkillFailure(Code.VERSION_CONFLICT);
    }

    /** Resolve an exact selection. Never infer a default version, switch runtimes or fall back to text. */
    public ResolvedSkill resolve(Key key, Target target, Mode mode, Capabilities capabilities) {
        var skill = skills.stream().filter(candidate -> candidate.key().equals(key)).findFirst()
                .orElseThrow(() -> new SkillFailure(Code.VERSION_NOT_FOUND));
        if (capabilities == null || !capabilities.target().equals(target)) {
            throw new SkillFailure(Code.CAPABILITY_UNVERIFIED);
        }
        return new ResolvedSkill(review, skill, mode, capabilities);
    }
}
