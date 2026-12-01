-- Run only after stopping the worker that owned the observed publication permit.
-- Bind repository_id, branch_name, request_id and fence from the inspected V29 row.
WITH cleared AS (
    DELETE FROM managed_review_branch_operations b
    WHERE b.kind = 'PUBLISH'
      AND b.repository_id = :repository_id AND b.branch_name = :branch_name
      AND b.operation_id = :request_id AND b.fence = :fence
      AND (b.state = 'PREPARING' OR (b.state = 'IN_FLIGHT' AND b.publication_rejected_at IS NOT NULL))
      AND NOT EXISTS (
          SELECT 1 FROM finding_publications p
          WHERE p.request_id = b.operation_id AND p.status = 'ATTEMPTED'
            AND (p.repository_id <> b.repository_id OR p.head_sha <> b.expected_head
                 OR p.attempted_at < b.created_at)
      )
    RETURNING b.operation_id, b.repository_id, b.expected_head, b.created_at
), removed AS (
    DELETE FROM finding_publications p USING cleared b
    WHERE p.request_id = b.operation_id AND p.repository_id = b.repository_id
      AND p.head_sha = b.expected_head AND p.attempted_at >= b.created_at
      AND p.status = 'ATTEMPTED'
    RETURNING p.request_id
)
SELECT (SELECT count(*) FROM cleared) AS branch_permits_cleared,
       (SELECT count(*) FROM removed) AS publication_attempts_cleared;
