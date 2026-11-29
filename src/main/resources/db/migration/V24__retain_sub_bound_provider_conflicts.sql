-- Conflicts can establish an overage together even when each observation is below the bound.
ALTER TABLE provider_usage_reports
    DROP CONSTRAINT provider_usage_reports_conflict_requires_overage;
