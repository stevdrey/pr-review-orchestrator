package io.github.stevdrey.prrevieworchestrator.adapters.ai;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewEvidence.Severity;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class OpenAiReviewOutput {
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    static final JsonNode SCHEMA = JSON.readTree("""
            {
              "type": "object", "additionalProperties": false,
              "required": ["head_sha", "findings"],
              "properties": {
                "head_sha": {"type": "string"},
                "findings": {
                  "type": "array",
                  "items": {
                    "type": "object", "additionalProperties": false,
                    "required": ["severity", "location", "summary", "evidence"],
                    "properties": {
                      "severity": {"type": "string", "enum": ["INFO", "LOW", "MEDIUM", "HIGH", "CRITICAL"]},
                      "location": {
                        "anyOf": [
                          {"type": "null"},
                          {
                            "type": "object", "additionalProperties": false,
                            "required": ["path", "side", "line"],
                            "properties": {
                              "path": {"type": "string"},
                              "side": {"type": "string", "enum": ["LEFT", "RIGHT"]},
                              "line": {"type": "integer"}
                            }
                          }
                        ]
                      },
                      "summary": {"type": "string"},
                      "evidence": {"type": "string"}
                    }
                  }
                }
              }
            }
            """);

    private OpenAiReviewOutput() {}

    static List<DeepReview.Finding> parse(String content, String headSha, List<DeepReview.DiffLine> evidenceLines) {
        return parse(content, headSha, evidenceLines, (line, excerpt) -> false);
    }

    static List<DeepReview.Finding> parse(String content, String headSha, List<DeepReview.DiffLine> evidenceLines,
            BiPredicate<DeepReview.DiffLine, String> sensitiveEvidence) {
        var root = JSON.readTree(content);
        fields(root, Set.of("head_sha", "findings"));
        var findings = root.path("findings");
        if (!headSha.equals(string(root.path("head_sha"), 64)) || !findings.isArray() || findings.size() > 20) {
            throw invalid();
        }
        var diff = evidenceLines.stream().collect(Collectors.toMap(DeepReview.DiffLine::location, Function.identity()));
        var result = new ArrayList<DeepReview.Finding>();
        for (var item : findings) {
            fields(item, Set.of("severity", "location", "summary", "evidence"));
            var severity = Severity.valueOf(string(item.path("severity"), 8));
            if (severity == Severity.UNKNOWN) throw invalid();
            var location = location(item.path("location"));
            String evidence = string(item.path("evidence"), 400);
            if (location == null) {
                if (diff.values().stream().noneMatch(line -> matchesEvidence(line, evidence, sensitiveEvidence))) {
                    throw invalid();
                }
            } else {
                var line = diff.get(location);
                if (line == null || !matchesEvidence(line, evidence, sensitiveEvidence)) throw invalid();
            }
            result.add(new DeepReview.Finding(severity, location, string(item.path("summary"), 800), evidence));
        }
        return List.copyOf(result);
    }

    private static boolean matchesEvidence(DeepReview.DiffLine line, String evidence,
            BiPredicate<DeepReview.DiffLine, String> sensitive) {
        return line.text().contains(evidence) && !sensitive.test(line, evidence);
    }

    private static DeepReview.Location location(JsonNode node) {
        if (node.isNull()) return null;
        fields(node, Set.of("path", "side", "line"));
        var line = node.path("line");
        if (!line.isIntegralNumber() || !line.canConvertToInt()) throw invalid();
        return new DeepReview.Location(string(node.path("path"), 1024),
                DeepReview.Side.valueOf(string(node.path("side"), 5)), line.asInt());
    }

    private static void fields(JsonNode value, Set<String> expected) {
        if (!value.isObject() || !new HashSet<>(value.propertyNames()).equals(expected)) throw invalid();
    }

    private static String string(JsonNode value, int maxLength) {
        if (!value.isString()) throw invalid();
        String text = value.asString();
        if (text.isBlank() || text.length() > maxLength) throw invalid();
        return text;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid structured review output");
    }
}
