-- Run only after stopping the worker that owned the observed advance permit.
-- Bind repository_id, branch_name, operation_id and fence from the inspected V29 row.
WITH cleared AS (
    DELETE FROM managed_review_branch_operations
    WHERE kind = 'ADVANCE' AND state = 'IN_FLIGHT' AND advance_rejected_at IS NOT NULL
      AND repository_id = :repository_id AND branch_name = :branch_name
      AND operation_id = :operation_id AND fence = :fence
    RETURNING operation_id
)
SELECT count(*) AS branch_permits_cleared FROM cleared;
