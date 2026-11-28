package io.github.stevdrey.prrevieworchestrator.domain;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/** Metadata from trusted adapters. Monetary values use integer USD millionths. */
public final class ProviderUsage {
    private ProviderUsage() {}

    public record Attribution(PullRequestId pr, String headSha, String provider, String model,
                              String billingAccount, LocalDate pricingEffectiveDate) {
        public Attribution {
            Objects.requireNonNull(pr);
            CommitSha.require(headSha);
            Objects.requireNonNull(pricingEffectiveDate);
            if (provider == null || !provider.matches("[a-z0-9_-]{1,32}")
                    || !validLabel(model) || !validLabel(billingAccount)) {
                throw new IllegalArgumentException("Invalid provider usage attribution");
            }
        }

        private static boolean validLabel(String label) {
            return label != null && label.matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}");
        }
    }

    /** Stable logical invocation ID; increment the ordinal only after a confirmed failure or no send. */
    public record Attempt(UUID invocationId, int ordinal, Attribution attribution, long maxTokens, long maxUsdMicros) {
        public Attempt {
            Objects.requireNonNull(invocationId);
            Objects.requireNonNull(attribution);
            if (ordinal < 1 || maxTokens < 1 || maxUsdMicros < 1) {
                throw new IllegalArgumentException("Invalid provider usage reservation");
            }
        }
    }

    public enum Outcome {
        UNKNOWN, SUCCEEDED, FAILED, NOT_SENT;

        public boolean terminal() { return this != UNKNOWN; }
        public boolean retryable() { return this == FAILED || this == NOT_SENT; }
    }

    public enum Reason {
        COMPLETED, PROVIDER_ERROR, RATE_LIMIT, TIMEOUT, USAGE_UNAVAILABLE, GUARD_DENIED, ADAPTER_ERROR;

        private boolean validFor(Outcome outcome) {
            return switch (outcome) {
                case SUCCEEDED -> this == COMPLETED;
                case FAILED -> this == PROVIDER_ERROR || this == RATE_LIMIT || this == TIMEOUT;
                case UNKNOWN -> this != COMPLETED && this != GUARD_DENIED;
                case NOT_SENT -> this == GUARD_DENIED;
            };
        }
    }

    /** Cumulative measured usage. Missing dimensions stay unknown, including on partial failures. */
    public record Usage(Long inputTokens, Long outputTokens, Long usdMicros) {
        public Usage {
            if (value(inputTokens) < 0 || value(outputTokens) < 0 || value(usdMicros) < 0
                    || Long.MAX_VALUE - value(inputTokens) < value(outputTokens)) {
                throw new IllegalArgumentException("Invalid measured usage");
            }
        }

        public long knownTokens() { return value(inputTokens) + value(outputTokens); }
        public long knownUsdMicros() { return value(usdMicros); }
        public boolean complete() { return inputTokens != null && outputTokens != null && usdMicros != null; }
        public boolean empty() { return inputTokens == null && outputTokens == null && usdMicros == null; }

        private static long value(Long value) { return value == null ? 0 : value; }
    }

    public record Report(UUID id, Outcome outcome, Reason reason, Usage usage) {
        public Report {
            Objects.requireNonNull(id);
            Objects.requireNonNull(outcome);
            Objects.requireNonNull(reason);
            Objects.requireNonNull(usage);
            if (!reason.validFor(outcome)
                    || (outcome == Outcome.NOT_SENT && !usage.empty())
                    || ((outcome == Outcome.SUCCEEDED || outcome == Outcome.FAILED) && !usage.complete())) {
                throw new IllegalArgumentException("Invalid provider usage report");
            }
        }
    }

    public static sealed class Failure extends RuntimeException permits SettlementFailure {
        public enum Code {
            GLOBAL_LIMIT, INSTALLATION_LIMIT, REPOSITORY_LIMIT, PR_LIMIT, ACCOUNTING_HOLD,
            ATTEMPT_CONFLICT, REPORT_CONFLICT, OUTCOME_UNKNOWN, STORE_UNAVAILABLE
        }

        private final Code code;

        public Failure(Code code) {
            super(code.name());
            this.code = code;
        }

        public Code code() { return code; }
    }

    /** Preserves the sanitized observation so the caller can retry accounting without a provider call. */
    public static final class SettlementFailure extends Failure {
        private final Attempt attempt;
        private final Report report;
        private final Code settlementCode;

        /** settlementCode is the ledger failure; retry only STORE_UNAVAILABLE. */
        public SettlementFailure(Attempt attempt, Report report, Code settlementCode) {
            super(Code.OUTCOME_UNKNOWN);
            this.attempt = Objects.requireNonNull(attempt);
            this.report = Objects.requireNonNull(report);
            this.settlementCode = Objects.requireNonNull(settlementCode);
        }

        public Attempt attempt() { return attempt; }
        public Report report() { return report; }
        public Code settlementCode() { return settlementCode; }
    }
}
