package io.github.stevdrey.prrevieworchestrator.adapters.ai;

import static io.github.stevdrey.prrevieworchestrator.adapters.ai.OpenAiReviewOutput.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.Severity;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Replays hand-authored CLI response shapes. Never starts Claude or contacts a provider.
 *
 * <p>Evidence checks run through the production {@link OpenAiReviewOutput#parse} validator. The envelope,
 * exit-code and prose checks exercise only the test-local {@link #replay} gate, which stands in for a proposed
 * adapter contract; no production Claude Code adapter enforces it yet.
 */
class ClaudeCodeReviewSpikeTest {
    private static final String BASE = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);
    private static final String PATH = "src/Invoice.java";
    private static final DeepReview.Location LEFT = new DeepReview.Location(PATH, DeepReview.Side.LEFT, 12);
    private static final DeepReview.Location RIGHT = new DeepReview.Location(PATH, DeepReview.Side.RIGHT, 12);
    private static final DeepReview.Input INPUT = new DeepReview.Input(new PullRequestId(new RepositoryScope(1, 2), 3),
            BASE, HEAD, 4, 0, 5, List.of(
                    new DeepReview.DiffLine(LEFT, DeepReview.Change.REMOVED, "return items * unitPrice;"),
                    new DeepReview.DiffLine(RIGHT, DeepReview.Change.ADDED, "return unitPrice;"),
                    new DeepReview.DiffLine(new DeepReview.Location(PATH, DeepReview.Side.RIGHT, 13),
                            DeepReview.Change.ADDED, "return total;")), "");

    @Test
    void normalizesBothDiffSidesAndKeepsGeneralFindingUnlocated() {
        var payload = JSON.createObjectNode().put("head_sha", HEAD);
        var findings = payload.putArray("findings");
        var added = findings.addObject().put("severity", "HIGH").put("summary", "Line total ignores quantity")
                .put("evidence", "return unitPrice;");
        added.putObject("location").put("path", PATH).put("side", "RIGHT").put("line", 12);
        var removed = findings.addObject().put("severity", "MEDIUM").put("summary", "Quantity calculation was removed")
                .put("evidence", "items * unitPrice");
        removed.putObject("location").put("path", PATH).put("side", "LEFT").put("line", 12);
        findings.addObject().put("severity", "LOW").put("summary", "Check multi-item invoice totals")
                .put("evidence", "return unitPrice;").putNull("location");

        var normalized = replay(0, completed(payload.toString()));
        assertEquals(List.of(
                new DeepReview.Finding(Severity.HIGH, RIGHT, "Line total ignores quantity", "return unitPrice;"),
                new DeepReview.Finding(Severity.MEDIUM, LEFT, "Quantity calculation was removed", "items * unitPrice"),
                new DeepReview.Finding(Severity.LOW, null, "Check multi-item invoice totals", "return unitPrice;")),
                normalized);
    }

    @Test
    void acceptsExplicitEmptyFindingsAsAnAdvisoryObservation() {
        assertTrue(replay(0, completed(emptyFindings(HEAD))).isEmpty());
    }

    @Test
    void rejectsDifferentHead() {
        assertThrows(IllegalArgumentException.class, () -> replay(0, completed(emptyFindings(BASE))));
    }

    /** Each excerpt exists elsewhere in the diff, so a downgrade to general or a side-blind lookup would pass. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"path\":\"src/Other.java\",\"side\":\"RIGHT\",\"line\":12}|return unitPrice;",
            "{\"path\":\"src/Invoice.java\",\"side\":\"LEFT\",\"line\":13}|return total;",
            "{\"path\":\"src/Invoice.java\",\"side\":\"RIGHT\",\"line\":14}|return unitPrice;"
    })
    void rejectsInvalidInlineCoordinatesWithoutDowngradingToGeneral(String location, String evidence) {
        assertThrows(IllegalArgumentException.class, () -> replay(0, completed(finding(location, evidence))));
    }

    @Test
    void rejectsInlineFindingWhoseExcerptIsNotOnThatLine() {
        assertThrows(IllegalArgumentException.class, () -> replay(0, completed(
                finding("{\"path\":\"src/Invoice.java\",\"side\":\"LEFT\",\"line\":12}", "return unitPrice;"))));
    }

    @Test
    void rejectsGeneralFindingWithNoMatchingExcerpt() {
        assertThrows(IllegalArgumentException.class,
                () -> replay(0, completed(finding("null", "return 0;"))));
    }

    @ParameterizedTest
    @MethodSource("blankOrMissingEvidence")
    void rejectsBlankOrMissingEvidence(String payload) {
        assertThrows(IllegalArgumentException.class, () -> replay(0, completed(payload)));
    }

    static Stream<String> blankOrMissingEvidence() {
        return Stream.of(finding("null", ""), finding("null", "   "), """
                {"head_sha":"%s","findings":[{"severity":"HIGH","location":null,"summary":"Check invoice total"}]}
                """.formatted(HEAD));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "LGTM",
            "{\"type\":\"result\"",
            "{\"subtype\":\"success\",\"is_error\":false,\"structured_output\":{}}",
            "{\"type\":{},\"subtype\":\"success\",\"is_error\":false,\"structured_output\":{}}",
            "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"LGTM\"}",
            "{\"type\":\"assistant\",\"subtype\":\"success\",\"is_error\":false,\"structured_output\":{}}",
            "{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"is_error\":true,\"structured_output\":{}}",
            "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"structured_output\":{}}",
            "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"structured_output\":null}"
    })
    void rejectsMissingStructuredOutputOrUnsuccessfulEnvelope(String envelope) {
        assertThrows(IllegalStateException.class, () -> replay(0, envelope));
    }

    @Test
    void rejectsNonzeroExitEvenWithSuccessfulEnvelope() {
        assertThrows(IllegalStateException.class, () -> replay(1, completed(emptyFindings(HEAD))));
    }

    /** Test-local envelope gate for a proposed adapter contract; every malformed stdout is IllegalStateException. */
    private static List<DeepReview.Finding> replay(int exitCode, String stdout) {
        JsonNode envelope;
        try {
            envelope = JSON.readTree(stdout);
        } catch (JacksonException e) {
            throw new IllegalStateException("Claude Code stdout is not a JSON envelope", e);
        }
        var output = envelope.path("structured_output");
        if (exitCode != 0 || !envelope.isObject() || !"result".equals(text(envelope.path("type")))
                || !"success".equals(text(envelope.path("subtype")))
                || !envelope.path("is_error").isBoolean() || envelope.path("is_error").asBoolean()
                || !output.isObject()) {
            throw new IllegalStateException("No completed structured Claude Code result");
        }
        return OpenAiReviewOutput.parse(output.toString(), INPUT.headSha(), INPUT.diff());
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.asString() : null;
    }

    private static String completed(String payload) {
        return """
                {"type":"result","subtype":"success","is_error":false,"structured_output":%s}
                """.formatted(payload);
    }

    private static String emptyFindings(String head) {
        return JSON.createObjectNode().put("head_sha", head).set("findings", JSON.createArrayNode()).toString();
    }

    private static String finding(String location, String evidence) {
        return """
                {"head_sha":"%s","findings":[{"severity":"HIGH","location":%s,
                "summary":"Check invoice total","evidence":"%s"}]}
                """.formatted(HEAD, location, evidence);
    }
}
