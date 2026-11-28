-- One database-wide coordination row. Zero quotas disable new billable calls by default.
CREATE TABLE provider_budget_policy (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    global_tokens bigint NOT NULL DEFAULT 0 CHECK (global_tokens >= 0),
    global_usd_micros bigint NOT NULL DEFAULT 0 CHECK (global_usd_micros >= 0),
    installation_tokens bigint NOT NULL DEFAULT 0 CHECK (installation_tokens >= 0),
    installation_usd_micros bigint NOT NULL DEFAULT 0 CHECK (installation_usd_micros >= 0),
    repository_tokens bigint NOT NULL DEFAULT 0 CHECK (repository_tokens >= 0),
    repository_usd_micros bigint NOT NULL DEFAULT 0 CHECK (repository_usd_micros >= 0),
    pr_tokens bigint NOT NULL DEFAULT 0 CHECK (pr_tokens >= 0),
    pr_usd_micros bigint NOT NULL DEFAULT 0 CHECK (pr_usd_micros >= 0),
    cleared_through_report bigint NOT NULL DEFAULT 0 CHECK (cleared_through_report >= 0)
);
INSERT INTO provider_budget_policy DEFAULT VALUES;

-- No prompts, provider payloads, credentials or raw errors. Retain keys across restarts and periods.
CREATE TABLE provider_usage_attempts (
    invocation_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    pr_number integer NOT NULL CHECK (pr_number > 0),
    head_sha text NOT NULL CHECK (head_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    provider text NOT NULL CHECK (provider ~ '^[a-z0-9_-]{1,32}$'),
    model text NOT NULL CHECK (model ~ '^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}$'),
    billing_account text NOT NULL CHECK (billing_account ~ '^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}$'),
    pricing_effective_date date NOT NULL,
    admitted_at timestamptz NOT NULL,
    budget_day date NOT NULL CHECK (budget_day = (admitted_at AT TIME ZONE 'UTC')::date),
    max_tokens bigint NOT NULL CHECK (max_tokens > 0),
    max_usd_micros bigint NOT NULL CHECK (max_usd_micros > 0),
    outcome text CHECK (outcome IN ('UNKNOWN', 'SUCCEEDED', 'FAILED', 'NOT_SENT')),
    input_tokens bigint CHECK (input_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    usd_micros bigint CHECK (usd_micros >= 0),
    charged_tokens bigint NOT NULL CHECK (charged_tokens >= 0),
    charged_usd_micros bigint NOT NULL CHECK (charged_usd_micros >= 0),
    CHECK (CASE
        WHEN outcome IS NULL OR outcome = 'UNKNOWN'
            THEN charged_tokens >= max_tokens AND charged_usd_micros >= max_usd_micros
        WHEN outcome = 'NOT_SENT'
            THEN charged_tokens = 0 AND charged_usd_micros = 0
        ELSE input_tokens IS NOT NULL AND output_tokens IS NOT NULL AND usd_micros IS NOT NULL
            AND charged_tokens = input_tokens + output_tokens AND charged_usd_micros = usd_micros
        END),
    PRIMARY KEY (invocation_id, ordinal),
    FOREIGN KEY (installation_id, repository_id)
        REFERENCES installation_repositories (installation_id, repository_id)
);
CREATE INDEX provider_usage_attempts_day_idx ON provider_usage_attempts (budget_day);

CREATE TABLE provider_usage_reports (
    invocation_id uuid NOT NULL,
    ordinal integer NOT NULL,
    report_id uuid NOT NULL,
    report_sequence bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    outcome text NOT NULL CHECK (outcome IN ('UNKNOWN', 'SUCCEEDED', 'FAILED', 'NOT_SENT')),
    reason text NOT NULL CHECK (reason IN ('COMPLETED', 'PROVIDER_ERROR', 'RATE_LIMIT', 'TIMEOUT',
        'USAGE_UNAVAILABLE', 'GUARD_DENIED', 'ADAPTER_ERROR')),
    input_tokens bigint CHECK (input_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    usd_micros bigint CHECK (usd_micros >= 0),
    exceeds_bound boolean NOT NULL,
    PRIMARY KEY (invocation_id, ordinal, report_id),
    FOREIGN KEY (invocation_id, ordinal) REFERENCES provider_usage_attempts (invocation_id, ordinal)
);
CREATE INDEX provider_usage_reports_overage_idx ON provider_usage_reports (report_sequence) WHERE exceeds_bound;
