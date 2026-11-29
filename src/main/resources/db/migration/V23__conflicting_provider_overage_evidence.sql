ALTER TABLE provider_usage_reports
    ADD COLUMN reconciliation_conflict boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT provider_usage_reports_conflict_requires_overage
        CHECK (NOT reconciliation_conflict OR exceeds_bound);
