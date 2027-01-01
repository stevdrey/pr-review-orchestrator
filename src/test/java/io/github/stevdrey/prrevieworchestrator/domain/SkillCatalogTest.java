package io.github.stevdrey.prrevieworchestrator.domain;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Mode.*;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Trust.*;
import static io.github.stevdrey.prrevieworchestrator.domain.SkillFailure.Code.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Capabilities;
import io.github.stevdrey.prrevieworchestrator.domain.ResolvedSkill.Review;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.*;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class SkillCatalogTest {
    private static final RepositoryScope SCOPE = new RepositoryScope(1, 2);
    private static final RepositoryScope OTHER = new RepositoryScope(3, 2);
    private static final Review REVIEW = new Review(new PullRequestId(SCOPE, 5), "b".repeat(40), "a".repeat(40));
    private static final Target HOST = new Target("example", "container");
    private static final Target LOCAL = new Target("example", "local");
    private static final HostedReference REFERENCE = new HostedReference("skill_Ab", "rev_X1");
    private static final Key KEY = new Key("java-review", "1");
    private static final String DIGEST = "d".repeat(64);
    private static final Catalog SOURCE = new Catalog("internal");
    private static final ReviewSkill MANAGED = new ReviewSkill(KEY, "Review Java.", SOURCE,
            APPROVED_FOR_ISOLATION, DIGEST, Set.of(LOCAL_DIRECTORY, HOSTED_REFERENCE), Map.of(HOST, REFERENCE));

    @Test
    void resolvesOnlyTheExactVersionAndPreservesFullProvenance() {
        var repo = new RepositoryBase(SCOPE, REVIEW.baseSha());
        var first = advice(KEY, DIGEST, repo);
        var second = advice(new Key(KEY.id(), "2"), "e".repeat(64), SOURCE);
        var input = new ArrayList<>(List.of(second, first));
        var catalog = new SkillCatalog(REVIEW, input);
        input.clear();
        var probe = new Capabilities(SCOPE, HOST, Set.of(ADVISORY_TEXT), false);
        var resolved = catalog.resolve(KEY, HOST, ADVISORY_TEXT, probe);

        assertEquals(REVIEW, resolved.review());
        assertEquals(KEY, resolved.skill().key());
        assertEquals(DIGEST, resolved.skill().sha256());
        assertEquals(repo, resolved.skill().source());
        assertTrue(resolved.hostedReference().isEmpty());
        assertEquals(resolved, new SkillCatalog(REVIEW, List.of(first, second)).resolve(KEY, HOST, ADVISORY_TEXT, probe));
        assertThrows(UnsupportedOperationException.class, () -> catalog.skills().clear());
        fails(VERSION_NOT_FOUND, () -> catalog.resolve(new Key(KEY.id(), "3"), HOST, ADVISORY_TEXT, probe));
    }

    @Test
    void catalogAliasesCannotChangeTheDigestOfAPinnedSource() {
        var next = new Key(KEY.id(), "2");
        var repo = new RepositoryBase(SCOPE, REVIEW.baseSha());
        fails(VERSION_CONFLICT, () -> new SkillCatalog(REVIEW, List.of(
                advice(KEY, DIGEST, repo), advice(next, "e".repeat(64), repo))));

        var conflict = hosted(next, HOST, "e".repeat(64));
        fails(VERSION_CONFLICT, () -> new SkillCatalog(REVIEW, List.of(MANAGED, conflict)));
        var other = hosted(next, new Target("other", "container"), "e".repeat(64));
        assertEquals(2, new SkillCatalog(REVIEW, List.of(MANAGED, other)).skills().size());
        assertEquals(2, new SkillCatalog(REVIEW, List.of(MANAGED, hosted(next, HOST, DIGEST))).skills().size());
    }

    @Test
    void rejectsDuplicateKeysAndRedefinitionsBeforeSelection() {
        var first = advice(KEY, DIGEST, SOURCE);
        fails(DUPLICATE_SKILL, () -> new SkillCatalog(REVIEW, List.of(first, advice(KEY, DIGEST, SOURCE))));
        for (var conflict : List.of(advice(KEY, "e".repeat(64), SOURCE),
                advice(KEY, DIGEST, new Catalog("other")), MANAGED)) {
            fails(VERSION_CONFLICT, () -> new SkillCatalog(REVIEW, List.of(first, conflict)));
            fails(VERSION_CONFLICT, () -> new SkillCatalog(REVIEW, List.of(conflict, first)));
        }
    }

    @Test
    void rejectsHeadContentAndForeignSourcesEvenOnDirectConstruction() {
        var probe = new Capabilities(SCOPE, HOST, Set.of(ADVISORY_TEXT), false);
        for (var source : List.of(new RepositoryBase(OTHER, REVIEW.baseSha()),
                new RepositoryBase(SCOPE, REVIEW.headSha()), new RepositoryBase(SCOPE, "c".repeat(40)))) {
            var skill = advice(KEY, DIGEST, source);
            fails(SOURCE_DENIED, () -> new SkillCatalog(REVIEW, List.of(skill)));
            fails(SOURCE_DENIED, () -> new ResolvedSkill(REVIEW, skill, ADVISORY_TEXT, probe));
        }
        assertThrows(IllegalArgumentException.class, () -> new Review(REVIEW.pr(), "main", REVIEW.headSha()));
        assertThrows(IllegalArgumentException.class, () -> new Review(REVIEW.pr(), REVIEW.baseSha(), "short"));
        assertThrows(IllegalArgumentException.class, () -> new Review(REVIEW.pr(), REVIEW.headSha(), REVIEW.headSha()));
    }

    @Test
    void negotiatesAnExplicitModeAndUsesOnlyItsRuntimeMapping() {
        var catalog = new SkillCatalog(REVIEW, List.of(MANAGED));
        var modes = EnumSet.of(HOSTED_REFERENCE);
        var hosted = new Capabilities(SCOPE, HOST, modes, true);
        modes.clear();
        var resolved = catalog.resolve(KEY, HOST, HOSTED_REFERENCE, hosted);
        assertEquals(REFERENCE, resolved.hostedReference().orElseThrow());
        assertEquals(HOST, resolved.capabilities().target());
        assertThrows(UnsupportedOperationException.class, () -> resolved.capabilities().supported().clear());
        assertFalse(resolved.toString().contains(REFERENCE.id()));

        var local = new Capabilities(SCOPE, LOCAL, Set.of(LOCAL_DIRECTORY, HOSTED_REFERENCE), true);
        assertTrue(catalog.resolve(KEY, LOCAL, LOCAL_DIRECTORY, local).hostedReference().isEmpty());
        fails(MAPPING_MISSING, () -> catalog.resolve(KEY, LOCAL, HOSTED_REFERENCE, local));
    }

    @Test
    void failsClosedOnMissingOrMismatchedCapabilityEvidence() {
        var catalog = new SkillCatalog(REVIEW, List.of(MANAGED));
        fails(CAPABILITY_UNVERIFIED, () -> catalog.resolve(KEY, HOST, HOSTED_REFERENCE, null));
        var foreign = new Capabilities(OTHER, HOST, Set.of(HOSTED_REFERENCE), true);
        fails(CAPABILITY_UNVERIFIED, () -> catalog.resolve(KEY, HOST, HOSTED_REFERENCE, foreign));
        var differentRuntime = new Capabilities(SCOPE, LOCAL, Set.of(HOSTED_REFERENCE), true);
        fails(CAPABILITY_UNVERIFIED, () -> catalog.resolve(KEY, HOST, HOSTED_REFERENCE, differentRuntime));
    }

    @Test
    void rejectsUnsupportedOrUnisolatedExecutionWithoutImplicitFallback() {
        var catalog = new SkillCatalog(REVIEW, List.of(MANAGED));
        var unsupported = new Capabilities(SCOPE, HOST, Set.of(ADVISORY_TEXT), true);
        fails(UNSUPPORTED_CAPABILITY, () -> catalog.resolve(KEY, HOST, HOSTED_REFERENCE, unsupported));
        fails(MODE_DENIED, () -> catalog.resolve(KEY, HOST, ADVISORY_TEXT, unsupported));
        for (var mode : List.of(HOSTED_REFERENCE, LOCAL_DIRECTORY)) {
            var unisolated = new Capabilities(SCOPE, HOST, Set.of(mode), false);
            fails(UNSUPPORTED_CAPABILITY, () -> new ResolvedSkill(REVIEW, MANAGED, mode, unisolated));
        }
    }

    private ReviewSkill advice(Key key, String digest, Source source) {
        return new ReviewSkill(key, "Review Java.", source, ADVISORY_ONLY, digest, Set.of(ADVISORY_TEXT), Map.of());
    }

    private ReviewSkill hosted(Key key, Target target, String digest) {
        return new ReviewSkill(key, "Review Java.", new Hosted(target), APPROVED_FOR_ISOLATION,
                digest, Set.of(HOSTED_REFERENCE), Map.of(target, REFERENCE));
    }

    private void fails(SkillFailure.Code code, Executable action) {
        var failure = assertThrows(SkillFailure.class, action);
        assertEquals(code, failure.code());
        assertEquals(code.name(), failure.getMessage());
        assertNull(failure.getCause());
    }
}
