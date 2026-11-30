-- Legacy head-only evidence remains valid for existing lifecycle consumers.
ALTER TABLE review_clean_evidence ADD COLUMN reviewed_base_sha text
    CHECK (reviewed_base_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$');
