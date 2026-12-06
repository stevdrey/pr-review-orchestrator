-- The deep-review one-shot claim records metadata before attempting provider egress.
-- Historical rows have no guidance provenance.
ALTER TABLE review_requests ADD COLUMN deep_guidance jsonb
    CHECK (deep_guidance IS NULL OR (request_trigger IS NOT DISTINCT FROM 'APPROVED_DEEP_REVIEW'
        AND state IN ('ATTEMPTED', 'NOT_SENT') AND jsonb_typeof(deep_guidance) = 'object'));
