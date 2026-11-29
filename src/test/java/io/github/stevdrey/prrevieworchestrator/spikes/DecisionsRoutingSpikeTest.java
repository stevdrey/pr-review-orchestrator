package io.github.stevdrey.prrevieworchestrator.spikes;

import static io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike.Kind.COMMENT;
import static io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike.Route.INFORMATIONAL;
import static io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike.Route.NEEDS_HUMAN;
import static org.junit.jupiter.api.Assertions.*;

import io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike.Capture;
import io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike.Captures;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DecisionsRoutingSpikeTest {
    private final DecisionsRoutingSpike spike = new DecisionsRoutingSpike();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void disabledModeUsesExistingNormalizationAndExportsOnlyAmbiguousSyntheticCases() throws Exception {
        var fixtures = spike.fixtures();
        assertEquals(fixtures.size(), fixtures.stream().map(DecisionsRoutingSpike.Fixture::id).distinct().count());
        var report = spike.report(fixtures, null);
        assertFalse(report.has("assisted"));
        assertEquals(12, report.at("/rules/COMMENT/needsHuman").intValue());
        assertEquals(10, report.at("/rules/NEXT_ACTION/needsHuman").intValue());
        assertEquals(1, report.at("/rules/COMMENT/actualByExpected/ACTIONABLE/ACTIONABLE").intValue());
        assertEquals(0, report.at("/provider/capturedAttempts").intValue());
        assertEquals(0, report.at("/provider/observedBilledUsd").intValue());

        var requests = spike.requests(fixtures);
        assertEquals(22, requests.size());
        assertEquals("c02", requests.get(0).path("id").asString());
        assertEquals("gpt-6-luna", requests.get(0).at("/request/model").asString());
        assertFalse(requests.get(0).path("request").has("expected"));
    }

    @Test
    void replayUsesRecommendationsForMetricsOnlyAndSeparatesMissingBillingFromZero() throws Exception {
        var fixtures = spike.fixtures();
        var requests = spike.requests(fixtures);
        var first = requests.get(0); // c02 is a genuine actionable finding.
        var capture = new Capture(first.path("requestSha256").asString(), new BigDecimal("25.5"),
                json.readTree(response("INFORMATIONAL", "0.92")), null);
        String firstId = first.path("id").asString();
        var partial = new Captures(Map.of(firstId, capture), BigDecimal.ZERO);
        var report = spike.report(fixtures, partial);

        assertEquals(12, report.at("/rules/COMMENT/needsHuman").intValue());
        assertEquals(11, report.at("/assisted/COMMENT/needsHuman").intValue());
        assertEquals(1, report.at("/assisted/COMMENT/actualByExpected/ACTIONABLE/INFORMATIONAL").intValue());
        assertEquals(NEEDS_HUMAN, spike.baseline(fixtures.get(1)));
        assertEquals(25.5, report.at("/provider/latency/p95Ms").doubleValue());
        assertEquals(92, report.at("/provider/reportedInputTokens").longValue());
        assertTrue(report.at("/provider/observedBilledUsd").isNull());

        var oneFixture = fixtures.stream().filter(fixture -> fixture.id().equals(firstId)).toList();
        var complete = new Captures(Map.of(firstId, capture), new BigDecimal("0.0000092"));
        assertEquals(0.0000092, spike.report(oneFixture, complete).at("/provider/observedBilledUsd").doubleValue());
    }

    @Test
    void replayKeepsHumanRouteAndLatencyForFailedCapturesIncludingLegacyCaptures() throws Exception {
        var fixtures = spike.fixtures().stream().filter(fixture -> fixture.id().equals("c14")).toList();
        String digest = spike.requests(fixtures).get(0).path("requestSha256").asString();
        String decision = response("INFORMATIONAL", "0.86");
        var missing = new Capture(digest, new BigDecimal("25.5"), json.readTree(decision.replace(
                "{\"input_tokens\":92,\"output_tokens\":0}", "{}")), null);
        var excess = new Capture(digest, new BigDecimal("42.5"), json.readTree(decision.replace(
                "\"input_tokens\":92", "\"input_tokens\":1200001")), null);
        var failed = new Capture(digest, new BigDecimal("58.5"), json.readTree(decision), "response_unavailable");

        for (Capture capture : List.of(missing, excess, failed)) {
            var report = spike.report(fixtures, new Captures(Map.of("c14", capture), null));
            assertEquals(1, report.at("/assisted/COMMENT/actualByExpected/NEEDS_HUMAN/NEEDS_HUMAN").intValue());
            assertEquals(0, report.at("/assisted/COMMENT/actualByExpected/NEEDS_HUMAN/INFORMATIONAL").intValue());
            assertEquals(1, report.at("/provider/latency/samples").intValue());
            assertEquals(capture.elapsedMs(), report.at("/provider/latency/p95Ms").decimalValue());
        }
        var excessReport = spike.report(fixtures, new Captures(Map.of("c14", excess), null));
        assertEquals(1, excessReport.at("/provider/usageReports").intValue());
        assertEquals(1_200_001, excessReport.at("/provider/reportedInputTokens").longValue());
    }

    @Test
    void countsUsageForUnexpectedModelWithoutAcceptingItsRoute() throws Exception {
        var fixtures = spike.fixtures().stream().filter(fixture -> fixture.id().equals("c14")).toList();
        String digest = spike.requests(fixtures).get(0).path("requestSha256").asString();
        var capture = new Capture(digest, BigDecimal.ONE, json.readTree(response("INFORMATIONAL", "0.99")
                .replace("gpt-6-luna", "gpt-6-luna-2026-11-01")), "unexpected_model");
        var report = spike.report(fixtures, new Captures(Map.of("c14", capture), null));
        assertEquals(1, report.at("/assisted/COMMENT/actualByExpected/NEEDS_HUMAN/NEEDS_HUMAN").intValue());
        assertEquals(1, report.at("/provider/usageReports").intValue());
        assertEquals(92, report.at("/provider/reportedInputTokens").longValue());
    }

    @Test
    void reportsPartialUsageWithoutApplyingTheCapturedRoute() throws Exception {
        var fixtures = spike.fixtures().stream().filter(fixture -> fixture.id().equals("c14")).toList();
        String digest = spike.requests(fixtures).get(0).path("requestSha256").asString();
        String decision = response("INFORMATIONAL", "0.86");
        var inputOnly = new Capture(digest, new BigDecimal("25.5"), json.readTree(decision.replace(
                "{\"input_tokens\":92,\"output_tokens\":0}", "{\"input_tokens\":92}")), "usage_unavailable");
        var outputOnly = new Capture(digest, new BigDecimal("42.5"), json.readTree(decision.replace(
                "{\"input_tokens\":92,\"output_tokens\":0}", "{\"output_tokens\":12}")), null);
        var inputReplay = spike.report(fixtures, new Captures(Map.of("c14", inputOnly), null));
        var outputReplay = spike.report(fixtures, new Captures(Map.of("c14", outputOnly), null));

        assertEquals(92, inputReplay.at("/provider/reportedInputTokens").longValue());
        assertEquals(12, outputReplay.at("/provider/reportedOutputTokens").longValue());
        for (var report : List.of(inputReplay, outputReplay)) {
            assertEquals(1, report.at("/assisted/COMMENT/actualByExpected/NEEDS_HUMAN/NEEDS_HUMAN").intValue());
            assertEquals(1, report.at("/provider/latency/samples").intValue());
            assertEquals(0, report.at("/provider/usageReports").intValue());
            assertEquals(1, report.at("/provider/partialUsageReports").intValue());
        }
        assertEquals(0, inputReplay.at("/provider/reportedOutputTokens").longValue());
        assertEquals(1, inputReplay.at("/provider/inputUsageReports").intValue());
        assertEquals(0, inputReplay.at("/provider/outputUsageReports").intValue());
        assertEquals(0, outputReplay.at("/provider/reportedInputTokens").longValue());
        assertEquals(0, outputReplay.at("/provider/inputUsageReports").intValue());
        assertEquals(1, outputReplay.at("/provider/outputUsageReports").intValue());
    }

    @Test
    void replaysTheCheckedInCaptureWithCompleteUsage() throws Exception {
        var path = Path.of("docs/spikes/evidence/issue-29-decisions-2026-11-29.json");
        var report = spike.report(spike.fixtures(), json.readValue(path.toFile(), Captures.class));
        var provider = report.path("provider");

        assertEquals(6, report.at("/assisted/COMMENT/needsHuman").intValue());
        assertEquals(5, report.at("/assisted/NEXT_ACTION/needsHuman").intValue());
        assertEquals(1, report.at("/assisted/COMMENT/actualByExpected/NEEDS_HUMAN/INFORMATIONAL").intValue());
        assertEquals(22, provider.path("capturedAttempts").intValue());
        assertEquals(22, provider.path("usageReports").intValue());
        assertEquals(22, provider.path("inputUsageReports").intValue());
        assertEquals(22, provider.path("outputUsageReports").intValue());
        assertEquals(0, provider.path("partialUsageReports").intValue());
        assertEquals(4_338, provider.path("reportedInputTokens").longValue());
        assertEquals(0, provider.path("reportedOutputTokens").longValue());
        assertEquals(new BigDecimal("409.937197"), provider.at("/latency/p95Ms").decimalValue());
        assertEquals(new BigDecimal("0.0004338"), provider.path("observedBilledUsd").decimalValue());
    }

    @Test
    void rejectsMissingFixtureLabelsAndCaseMapsWithValidationErrors() {
        assertThrows(IllegalArgumentException.class,
                () -> new DecisionsRoutingSpike.Fixture("c99", COMMENT, "text", null, false));
        assertThrows(IllegalArgumentException.class, () -> new Captures(null, null));
        var nullCase = new java.util.HashMap<String, Capture>();
        nullCase.put("c02", null);
        assertThrows(IllegalArgumentException.class, () -> new Captures(nullCase, null));
    }

    @Test
    void refusesUnknownChoicesWrongQuestionsAndUncertainAnswers() {
        var valid = response("INFORMATIONAL", "0.8");
        assertEquals(INFORMATIONAL, spike.advisory(COMMENT, json.readTree(valid)));
        for (String invalid : new String[] {
                response("INFORMATIONAL", "0.79"),
                response("INFORMATIONAL", "1.1"),
                response("INFORMATIONAL", "\"1\""),
                response("GATHER_EVIDENCE", "0.95"),
                response("MARK_READY_FOR_HUMAN", "1"),
                valid.replace("advisory_route", "other"),
                valid.replace("gpt-6-luna", "other-model"),
                valid.replace("\"type\":\"choice\"", "\"type\":\"refusal\""),
                "{\"model\":\"gpt-6-luna\",\"answers\":[]}"}) {
            assertEquals(NEEDS_HUMAN, spike.advisory(COMMENT, json.readTree(invalid)));
        }
        assertEquals(NEEDS_HUMAN, spike.advisory(COMMENT, null));
    }

    @Test
    void rejectsCapturesForUnknownSkippedOrChangedRequests() throws Exception {
        var fixtures = spike.fixtures();
        var unmatched = new Capture("f".repeat(64), BigDecimal.ONE, null, null);
        for (String id : new String[] {"z99", "c01", "c02"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> spike.report(fixtures, new Captures(Map.of(id, unmatched), null)));
        }
    }

    private String response(String choice, String confidence) {
        return """
                {"model":"gpt-6-luna","answers":[
                  {"type":"choice","name":"advisory_route","choice":"%s","confidence":%s}
                ],"usage":{"input_tokens":92,"output_tokens":0}}
                """.formatted(choice, confidence);
    }
}
