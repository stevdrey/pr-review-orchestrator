package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Private operator read model. Scope choices and data must come from the same authorized snapshot. */
public interface OperatorDashboard {
    Snapshot read(long actor, String tokenDigest, Long installation, Long repository, Integer before);

    record Snapshot(Instant observedAt, List<RepositoryScope> choices, RepositoryScope selected,
            Usage usage, List<Review> reviews, boolean more, List<Alert> alerts, long alertCount) {}

    record Usage(BigDecimal measuredMicros, BigDecimal chargedMicros, BigDecimal chargedTokens, long unresolved) {}

    record Review(int number, String head, String state, String ci, String intervention, long requests,
            Usage usage, List<Findings> findings) {}

    record Findings(String kind, String severity, String status, long count) {}

    record Alert(String type, String reason, Integer number, String head, Instant since) {}
}
