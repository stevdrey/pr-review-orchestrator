package io.github.stevdrey.prrevieworchestrator.domain;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Mode.*;
import static io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.Trust.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.domain.ReviewSkill.*;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewSkillTest {
    private static final Key KEY = new Key("review-pr", "1.0.0");
    private static final String DESCRIPTION = "Review repository conventions.";
    private static final String SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final Catalog CATALOG = new Catalog("internal");
    private static final Target TARGET = new Target("provider", "api");
    private static final HostedReference REFERENCE = new HostedReference("skill-42", "7");
    private static final Map<Target, HostedReference> MAPPINGS = Map.of(TARGET, REFERENCE);

    @ParameterizedTest
    @ValueSource(strings = {"", "Review", "review_pr", "-pr", "pr-", "a--b", "a b", "../pr", "pr\n", "á"})
    void rejectsIdsOutsideTheRepositorySkillGrammar(String id) {
        assertThrows(IllegalArgumentException.class, () -> new Key(id, "1"));
    }

    @Test
    void acceptsUpToSixtyFourCharactersInAnId() {
        String id = "a1-b".repeat(16);
        assertEquals(id, new Key(id, "1").id());
        assertThrows(IllegalArgumentException.class, () -> new Key(id + "x", "1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "latest", "LaTest", "DEFAULT", "Head"})
    void rejectsUnpinnedVersionsForBothSkillAndMapping(String version) {
        assertThrows(IllegalArgumentException.class, () -> new Key("review-pr", version));
        assertThrows(IllegalArgumentException.class, () -> new HostedReference("skill-42", version));
    }

    @Test
    void restrictsOriginAndMappingIdsToBoundedTokens() {
        assertThrows(IllegalArgumentException.class, () -> new Catalog("../catalog"));
        assertThrows(IllegalArgumentException.class, () -> new Target("a".repeat(33), "api"));
        assertThrows(IllegalArgumentException.class, () -> new Target("provider", "api/v2"));
        assertThrows(IllegalArgumentException.class, () -> new HostedReference("https://host/skill", "1"));
        assertThrows(IllegalArgumentException.class, () -> new HostedReference("skill", "1".repeat(129)));
    }

    @Test
    void boundsDescriptionsAndRequiresCanonicalSha256() {
        assertEquals(1024, advisory("a".repeat(1024), SHA256).description().length());
        for (var description : Set.of("", "  ", "hidden\ncontrol", "a".repeat(1025))) {
            assertThrows(IllegalArgumentException.class, () -> advisory(description, SHA256));
        }
        for (var digest : Set.of("a".repeat(40), "A".repeat(64), "z".repeat(64), SHA256 + "0")) {
            assertThrows(IllegalArgumentException.class, () -> advisory(DESCRIPTION, digest));
        }
    }

    @Test
    void checksTheExactArtifactBytesAgainstAKnownDigest() {
        var skill = advisory(DESCRIPTION, SHA256);
        skill.verifyContent("abc".getBytes(StandardCharsets.UTF_8));
        var failure = assertThrows(SkillFailure.class,
                () -> skill.verifyContent("abc\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals(SkillFailure.Code.DIGEST_MISMATCH, failure.code());
    }

    @Test
    void copiesModesAndMappingsAndKeepsSensitiveMetadataOutOfDiagnostics() {
        var modes = EnumSet.of(HOSTED_REFERENCE);
        var mappings = new HashMap<>(MAPPINGS);
        var skill = new ReviewSkill(KEY, DESCRIPTION, new Hosted(TARGET), APPROVED_FOR_ISOLATION,
                SHA256, modes, mappings);
        modes.clear();
        mappings.clear();
        assertEquals(Set.of(HOSTED_REFERENCE), skill.modes());
        assertEquals(MAPPINGS, skill.mappings());
        assertThrows(UnsupportedOperationException.class, () -> skill.modes().clear());
        assertThrows(UnsupportedOperationException.class, () -> skill.mappings().clear());
        assertFalse(skill.toString().contains(DESCRIPTION));
        assertFalse(skill.toString().contains(REFERENCE.id()));
        assertFalse(REFERENCE.toString().contains(REFERENCE.id()));
    }

    @Test
    void repositoryAdviceRequiresAPinnedBaseAndCannotAcquireExecutionPrivileges() {
        var scope = new RepositoryScope(1, 2);
        assertThrows(IllegalArgumentException.class, () -> new RepositoryBase(scope, "main"));
        var base = new RepositoryBase(scope, "b".repeat(40));
        assertEquals(base, new ReviewSkill(KEY, DESCRIPTION, base, ADVISORY_ONLY,
                SHA256, Set.of(ADVISORY_TEXT), Map.of()).source());
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, base,
                APPROVED_FOR_ISOLATION, SHA256, Set.of(LOCAL_DIRECTORY), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, CATALOG,
                ADVISORY_ONLY, SHA256, Set.of(ADVISORY_TEXT, LOCAL_DIRECTORY), Map.of()));
    }

    @Test
    void requiresConsistentModesAndProviderMappings() {
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, CATALOG,
                ADVISORY_ONLY, SHA256, Set.of(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, CATALOG,
                APPROVED_FOR_ISOLATION, SHA256, Set.of(LOCAL_DIRECTORY), MAPPINGS));
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, CATALOG,
                APPROVED_FOR_ISOLATION, SHA256, Set.of(HOSTED_REFERENCE), Map.of()));
    }

    @Test
    void hostedSourcesBindToExactlyOneRuntimeAndMode() {
        var other = new Target("provider", "cli");
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, new Hosted(other),
                APPROVED_FOR_ISOLATION, SHA256, Set.of(HOSTED_REFERENCE), MAPPINGS));
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, new Hosted(TARGET),
                APPROVED_FOR_ISOLATION, SHA256, Set.of(HOSTED_REFERENCE), Map.of(TARGET, REFERENCE, other, REFERENCE)));
        assertThrows(IllegalArgumentException.class, () -> new ReviewSkill(KEY, DESCRIPTION, new Hosted(TARGET),
                APPROVED_FOR_ISOLATION, SHA256, Set.of(HOSTED_REFERENCE, LOCAL_DIRECTORY), MAPPINGS));
    }

    private ReviewSkill advisory(String description, String digest) {
        return new ReviewSkill(KEY, description, CATALOG, ADVISORY_ONLY, digest, Set.of(ADVISORY_TEXT), Map.of());
    }
}
