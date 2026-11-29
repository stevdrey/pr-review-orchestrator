ALTER TABLE review_requests DROP CONSTRAINT review_requests_request_trigger_check;
ALTER TABLE review_requests ADD CONSTRAINT review_requests_request_trigger_check CHECK (request_trigger IN
    ('PR_OPENED', 'PR_READY', 'PR_SYNCHRONIZE', 'PR_REOPENED', 'SANDBOX_OPERATOR',
     'PLANNED_REREVIEW', 'COMMENT', 'REVIEW', 'APPROVED_DEEP_REVIEW'));
ALTER TABLE review_requests ADD CONSTRAINT review_requests_deep_review_scope_check
    CHECK (request_trigger IS DISTINCT FROM 'APPROVED_DEEP_REVIEW' OR
        (provider = 'openai' AND stage = 'DEEP' AND planned_command_id IS NULL AND source_delivery_id IS NULL));
