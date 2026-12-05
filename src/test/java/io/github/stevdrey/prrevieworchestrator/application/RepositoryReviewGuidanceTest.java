package io.github.stevdrey.prrevieworchestrator.application;

import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RepositoryReviewGuidanceTest {
    private static final String BASE = "b".repeat(40);
    private static final String HEAD = "a".repeat(40);
    private static final RepositoryScope SCOPE = new RepositoryScope(1, 2);

    @Test
    void selectsScopedAgentsAcceptedAdrsAndMatchingSkillsInStableOrder() {
        var source = new Fixture(Map.ofEntries(
                Map.entry("AGENTS.md", "Root."),
                Map.entry("src/AGENTS.md", "Source."),
                Map.entry("src/área uno/AGENTS.md", "Local."),
                Map.entry("outside/AGENTS.md", "Context-only path."),
                Map.entry("docs/adr/0010-runtime.md", "# Choice\n\n**Status** Accepted for use.\n\n## Decision\nRuntime."),
                Map.entry("docs/adr/0011-future.md", "# Proposed\n**Status:** Proposed\n\n## Decision\n**Status:** Accepted"),
                Map.entry("docs/adr/0012-conflict.md", "# Conflicting\n**Status:** Accepted\n**Status** Superseded"),
                Map.entry(".agents/skills/arithmetic/SKILL.md", "Review arithmetic."),
                Map.entry(".agents/skills/base/SKILL.md", "General review."),
                Map.entry(".github/review-skills.json", """
                        [
                          {"prefix":"src/área uno","skill":"arithmetic"},
                          {"prefix":"","skill":"base"},
                          {"prefix":"src","skill":"arithmetic"},
                          {"prefix":"src/ar","skill":"missing"},
                          {"prefix":"outside","skill":"missing"}
                        ]
                        """)));
        var changes = List.of(line("src/área uno/Example.java", DeepReview.Change.ADDED),
                line("src/array/File.java", DeepReview.Change.REMOVED),
                line("outside/Context.java", DeepReview.Change.CONTEXT));

        var first = loader(source).load(input(changes));
        var reversed = new ArrayList<>(changes);
        Collections.reverse(reversed);
        var second = loader(source).load(input(reversed));

        assertEquals(first.provenance(), second.provenance());
        assertEquals(List.of("AGENTS.md", "src/AGENTS.md", "src/área uno/AGENTS.md",
                "docs/adr/0010-runtime.md", ".agents/skills/arithmetic/SKILL.md", ".agents/skills/base/SKILL.md"),
                first.excerpts().stream().map(ReviewGuidance.Excerpt::path).toList());
        assertEquals(BASE, first.provenance().baseSha());
        assertEquals(2, source.closes);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[{\"prefix\":\"..\",\"skill\":\"review\"}]",
        "[{\"prefix\":\"\",\"skill\":\"../review\"}]",
        "[{\"prefix\":\"\",\"skill\":\"review\",\"skill\":\"other\"}]",
        "[{\"prefix\":\"\",\"skill\":\"missing\"}]",
        "[] {}"
    })
    void failsClosedForMalformedOrMissingSkillRules(String rules) {
        var source = new Fixture(Map.of(".github/review-skills.json", rules));
        assertEquals(ReviewRequestFailure.Code.HUMAN_INTERVENTION_REQUIRED, assertThrows(ReviewRequestFailure.class,
                () -> loader(source).load(input(List.of(line("Sample.java", DeepReview.Change.ADDED))))).code());
        assertEquals(1, source.closes);
    }

    @Test
    void redactsBeforeTruncatingAtUtf8BoundariesAndBudgetsCategoriesIndependently() {
        var source = new Fixture(Map.of(
                "AGENTS.md", "GITHUB_TOKEN=secret-root-value\n" + "😀".repeat(1_050),
                "src/AGENTS.md", "Local.",
                "docs/adr/0001-policy.md", "**Status:** Accepted\nPolicy.",
                ".github/review-skills.json", "[{\"prefix\":\"\",\"skill\":\"review\"}]",
                ".agents/skills/review/SKILL.md", "Use defensive review."));
        var guidance = loader(source).load(input(List.of(line("src/Example.java", DeepReview.Change.ADDED))));
        var entry = guidance.excerpts().getFirst();
        var evidence = guidance.provenance().sources().getFirst();

        assertTrue(entry.text().startsWith("[REDACTED]\n"));
        assertFalse(entry.text().contains("secret-root-value"));
        assertFalse(entry.text().contains("\ufffd"));
        assertEquals(4_095, evidence.excerptBytes());
        assertTrue(evidence.redacted());
        assertTrue(evidence.truncated());
        assertEquals(List.of("AGENTS.md", "docs/adr/0001-policy.md", ".agents/skills/review/SKILL.md"),
                guidance.excerpts().stream().map(ReviewGuidance.Excerpt::path).toList());
    }

    @Test
    void oversizedSourceIsRejectedBeforeItsContentIsRead() {
        var source = new Fixture(Map.of("AGENTS.md", "a".repeat(16_385)));
        assertEquals(ReviewRequestFailure.Code.HUMAN_INTERVENTION_REQUIRED, assertThrows(ReviewRequestFailure.class,
                () -> loader(source).load(input(List.of(line("Sample.java", DeepReview.Change.ADDED))))).code());
        assertEquals(List.of(), source.reads);
        assertEquals(1, source.closes);
    }

    @Test
    void emptySnapshotProducesEmptyProvenance() {
        var source = new Fixture(Map.of());
        assertEquals(List.of(), loader(source).load(input(List.of(line("Sample.java", DeepReview.Change.ADDED))))
                .provenance().sources());
    }

    private RepositoryReviewGuidance loader(Fixture source) {
        return new RepositoryReviewGuidance(source, new ReviewPromptRedaction(null));
    }

    private DeepReview.Input input(List<DeepReview.DiffLine> diff) {
        return new DeepReview.Input(new PullRequestId(SCOPE, 3), BASE, HEAD, 0, 0, 4, diff, "");
    }

    private DeepReview.DiffLine line(String path, DeepReview.Change change) {
        var side = change == DeepReview.Change.REMOVED ? DeepReview.Side.LEFT : DeepReview.Side.RIGHT;
        return new DeepReview.DiffLine(new DeepReview.Location(path, side, 1), change, "source");
    }

    private static final class Fixture implements ReviewGuidanceSource {
        private final Map<String, Blob> files = new LinkedHashMap<>();
        private final Map<Blob, String> content = new LinkedHashMap<>();
        private final List<Blob> reads = new ArrayList<>();
        private int closes;

        private Fixture(Map<String, String> entries) {
            entries.forEach((path, text) -> {
                var blob = new Blob(Integer.toHexString(files.size()) + "0".repeat(39),
                        text.getBytes(StandardCharsets.UTF_8).length);
                files.put(path, blob);
                content.put(blob, text);
            });
        }

        @Override
        public Snapshot open(RepositoryScope scope, String baseSha) {
            assertEquals(SCOPE, scope);
            assertEquals(BASE, baseSha);
            return new Snapshot() {
                @Override public Map<String, Blob> files() { return files; }

                @Override public String read(Blob blob) {
                    reads.add(blob);
                    return content.get(blob);
                }

                @Override public void close() { closes++; }
            };
        }
    }
}
