package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcFixWorkerAttempts implements ProposeFix.Attempts {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public JdbcFixWorkerAttempts(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
    }

    public boolean operatorAllowed(RepositoryScope scope, long operatorId) {
        return Boolean.TRUE.equals(withDeadline(() -> jdbc.queryForObject(
                "SELECT fix_worker_operator_allowed(?, ?, ?)", Boolean.class,
                scope.installationId(), scope.repositoryId(), operatorId)));
    }

    @Override
    public boolean reserve(UUID id, Approval approval) {
        var pr = approval.pr();
        return Boolean.TRUE.equals(withDeadline(() -> jdbc.queryForObject(
                "SELECT reserve_fix_worker_attempt(?, ?, ?, ?, ?, ?, ?, ?)", Boolean.class,
                id, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                approval.headSha(), approval.operatorId(), approval.archiveSha256(), approval.imageId())));
    }

    @Override
    public Status finish(UUID id, Approval approval, Status status, String patchSha256) {
        var pr = approval.pr();
        String outcome = withDeadline(() -> jdbc.queryForObject(
                "SELECT finish_fix_worker_attempt(?, ?, ?, ?, ?, ?, ?, ?)", String.class,
                id, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                approval.headSha(), approval.operatorId(), status.name(), patchSha256));
        if (outcome == null) throw new IllegalStateException("FIX_WORKER_ATTEMPT_LOST");
        return Status.valueOf(outcome);
    }

    private <T> T withDeadline(Supplier<T> operation) {
        return transaction.execute(tx -> {
            PostgresDeadlines.apply(jdbc, Duration.ofSeconds(5));
            return operation.get();
        });
    }
}
