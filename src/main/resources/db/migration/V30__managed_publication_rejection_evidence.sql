-- Retain definitive rejection evidence on the exact branch operation until its fence is released.
ALTER TABLE managed_review_branch_operations ADD COLUMN publication_rejected_at timestamptz;
ALTER TABLE managed_review_branch_operations ADD CHECK (
    publication_rejected_at IS NULL OR (kind = 'PUBLISH' AND state = 'IN_FLIGHT')
);
