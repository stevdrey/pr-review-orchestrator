package io.github.stevdrey.prrevieworchestrator.adapters.persistence;

import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** One current disposition per retained identity, including pending findings from earlier heads. */
final class EffectiveFindings {
    private EffectiveFindings() {}

    static <T> List<T> query(JdbcTemplate jdbc, PullRequestId pr, String headSha, String query,
            RowMapper<T> mapper, Object... extra) {
        long installation = pr.scope().installationId();
        long repository = pr.scope().repositoryId();
        Object[] parameters = {
            installation, repository, pr.number(),
            installation, repository, pr.number(),
            headSha, installation, repository, pr.number(),
            installation, repository, pr.number()
        };
        var args = java.util.Arrays.copyOf(parameters, parameters.length + extra.length);
        System.arraycopy(extra, 0, args, parameters.length, extra.length);
        return jdbc.query(JdbcGeneralFeedbackStore.LAST_HEAD + ", "
                + JdbcGeneralFeedbackStore.EFFECTIVE_INLINE_FINDING_CTES + """
            , inline_rows AS (
                SELECT DISTINCT ON (coalesce(stable_finding_id, id))
                    id, stable_finding_id, source_kind, severity, status, thread_resolved
                FROM effective_inline_findings
                ORDER BY coalesce(stable_finding_id, id), pending DESC, at_round DESC NULLS LAST,
                    linked_at DESC NULLS LAST, id DESC
            ), general_effective AS (
            """ + JdbcGeneralFeedbackStore.EFFECTIVE_GENERAL_FINDINGS + """
            ), general_status AS (
                SELECT stable_finding_id,
                    CASE WHEN bool_and(decision IS NOT DISTINCT FROM 'DISMISSED') THEN 'DISMISSED'
                         WHEN bool_and(decision IS NOT NULL) THEN 'ACKNOWLEDGED'
                         ELSE 'OPEN' END AS status
                FROM general_effective GROUP BY stable_finding_id
            ), general_rows AS (
                SELECT DISTINCT ON (e.stable_finding_id)
                    e.id, e.stable_finding_id, e.source_kind, e.severity, g.status, e.thread_resolved
                FROM general_effective e JOIN general_status g USING (stable_finding_id)
                ORDER BY e.stable_finding_id, e.id
            ), legacy_rows AS (
                SELECT f.id, f.stable_finding_id, f.source_kind, f.severity, f.status, f.thread_resolved
                FROM findings f JOIN review_cycles c ON c.id = f.review_cycle_id
                WHERE c.installation_id = ? AND c.repository_id = ? AND c.pr_number = ?
                    AND f.source_kind IN ('REVIEW', 'ISSUE_COMMENT') AND f.stable_finding_id IS NULL
            ), effective AS (
                SELECT * FROM inline_rows UNION ALL SELECT * FROM general_rows
                UNION ALL SELECT * FROM legacy_rows
            )
            """ + query, mapper, args);
    }
}
