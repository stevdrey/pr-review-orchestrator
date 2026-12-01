package io.github.stevdrey.prrevieworchestrator.domain;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.TreeMap;

/** Validated, SHA-bound findings ready for placement by a repository adapter. */
public final class FindingPublication {
    private FindingPublication() {}

    /** BASE_UNCONFIRMED: the managed head was re-read after the send, but the base SHA moved. */
    public enum Status { EMPTY, PUBLISHED, HEAD_UNCONFIRMED, BASE_UNCONFIRMED, DUPLICATE }
    public record Receipt(Status status, Long reviewId, boolean branchReleasePending) {
        public Receipt(Status status, Long reviewId) {
            this(status, reviewId, false);
        }
    }
    /** Internal handoff to keep the branch fence when publication cleanup could not be confirmed. */
    public static final class CleanupUnconfirmed extends RuntimeException {}
    public record Item(String id, DeepReview.Finding finding) {}

    public static List<Item> validate(DeepReview.Input input, DeepReview.Result result) {
        if (result.status() != DeepReview.Status.COMPLETED || result.requestId() == null
                || !input.pr().equals(result.pr()) || !input.baseSha().equals(result.baseSha())
                || !input.headSha().equals(result.headSha()) || input.expectedVersion() != result.stateVersion()
                || input.headEpoch() != result.headEpoch() || result.provider() == null
                || !result.provider().matches("[a-z0-9_-]{1,32}") || !usable(result.model(), 128)
                || !usable(result.responseId(), 256) || result.findings().size() > 20) {
            throw invalid();
        }
        var items = new TreeMap<String, Item>();
        for (var finding : result.findings()) {
            if (finding.severity() == null || finding.severity() == ReviewEvidence.Severity.UNKNOWN
                    || !usable(finding.summary(), 800) || !usable(finding.evidence(), 400)
                    || input.diff().stream().noneMatch(line -> line.text().contains(finding.evidence())
                        && (finding.location() == null || finding.location().equals(line.location())))) {
                throw invalid();
            }
            var location = finding.location();
            var scope = input.pr().scope();
            String id = fingerprint("finding-v1", Long.toString(scope.installationId()),
                    Long.toString(scope.repositoryId()), Integer.toString(input.pr().number()),
                    input.baseSha(), input.headSha(), result.provider(), finding.severity().name(),
                    location == null ? "" : location.path(), location == null ? "" : location.side().name(),
                    location == null ? "" : Integer.toString(location.line()), finding.summary(), finding.evidence());
            items.putIfAbsent(id, new Item(id, finding));
        }
        return List.copyOf(items.values());
    }

    private static boolean usable(String text, int max) {
        return text != null && !text.isBlank() && text.length() <= max
                && text.codePoints().noneMatch(c -> c == 0 || (c >= 0xd800 && c <= 0xdfff));
    }

    private static String fingerprint(String... values) {
        var framed = new StringBuilder();
        for (String value : values) framed.append(value.length()).append(':').append(value);
        return Sha256.hex(framed.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid deep review findings for publication");
    }
}
