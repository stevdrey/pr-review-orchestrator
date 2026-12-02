-- A current read of the old ref is insufficient proof that an ambiguous PATCH did not occur.
ALTER TABLE managed_review_branch_operations ADD COLUMN advance_rejected_at timestamptz;
ALTER TABLE managed_review_branch_operations ADD CHECK (
    advance_rejected_at IS NULL OR (kind = 'ADVANCE' AND state = 'IN_FLIGHT')
);
