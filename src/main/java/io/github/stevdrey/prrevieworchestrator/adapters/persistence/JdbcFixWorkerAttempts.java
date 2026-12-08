package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import java.time.Duration;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcFixWorkerAttempts implements ProposeFix.Attempts {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RepositoryAuthorization authorization;

    public JdbcFixWorkerAttempts(JdbcTemplate jdbc, PlatformTransactionManager manager,
            RepositoryAuthorization authorization) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.authorization = authorization;
    }

    @Override
    public boolean reserve(UUID id, Approval approval) {
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            PostgresDeadlines.apply(jdbc, Duration.ofSeconds(5));
            if (!eligible(approval)) return false;
            var pr = approval.pr();
            return jdbc.update("""
                    INSERT INTO fix_worker_attempts (attempt_id, installation_id, repository_id,
                        pr_number, head_sha, operator_id, archive_sha256, image_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, id, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                    approval.headSha(), approval.operatorId(), approval.archiveSha256(), approval.imageId()) == 1;
        }));
    }

    @Override
    public Status finish(UUID id, Approval approval, Status status, String patchSha256) {
        return transaction.execute(tx -> {
            PostgresDeadlines.apply(jdbc, Duration.ofSeconds(5));
            var outcome = status == Status.PROPOSED && !eligible(approval) ? Status.STALE : status;
            var pr = approval.pr();
            if (jdbc.update("""
                    UPDATE fix_worker_attempts SET status = ?, patch_sha256 = ?, finished_at = clock_timestamp()
                    WHERE attempt_id = ? AND status = 'RUNNING' AND
                        (installation_id, repository_id, pr_number, head_sha) = (?, ?, ?, ?)
                    """, outcome.name(), outcome == Status.PROPOSED ? patchSha256 : null, id,
                    pr.scope().installationId(), pr.scope().repositoryId(), pr.number(), approval.headSha()) != 1) {
                throw new IllegalStateException("FIX_WORKER_ATTEMPT_LOST");
            }
            return outcome;
        });
    }

    private boolean eligible(Approval approval) {
        var pr = approval.pr();
        try {
            authorization.requireAuthorized(pr.scope());
        } catch (AuthorizationDenied denied) {
            return false;
        }
        if (new JdbcRepositoryPolicy(jdbc).lockCurrent(pr.scope()).held()) return false;
        return !jdbc.queryForList("""
                SELECT 1 FROM pr_review_states p JOIN fix_worker_operators o USING (installation_id, repository_id)
                WHERE (p.installation_id, p.repository_id, p.pr_number) = (?, ?, ?)
                    AND p.head_sha = ? AND p.state <> 'PAUSED'
                    AND (o.database_role, o.operator_id) = (session_user, ?)
                FOR SHARE OF p, o
                """, Integer.class, pr.scope().installationId(), pr.scope().repositoryId(), pr.number(),
                approval.headSha(), approval.operatorId()).isEmpty();
    }
}
