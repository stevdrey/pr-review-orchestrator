package io.github.stevdrey.prrevieworchestrator.adapters.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Objects;

/** Account-verified USD per million tokens for the pinned model on the standard tier. */
record OpenAiReviewPricing(LocalDate effectiveDate, BigDecimal input, BigDecimal cached, BigDecimal output) {
    static final String MODEL = "gpt-5.4-2026-03-05";
    static final int MAX_INPUT_TOKENS = 1_050_000;
    private static final int LONG_INPUT_THRESHOLD = 272_000;
    private static final BigDecimal LONG_INPUT_MULTIPLIER = new BigDecimal("2");
    private static final BigDecimal LONG_OUTPUT_MULTIPLIER = new BigDecimal("1.5");

    OpenAiReviewPricing {
        Objects.requireNonNull(effectiveDate);
        checkRate(input);
        checkRate(cached);
        checkRate(output);
        if (cached.compareTo(input) > 0) throw new IllegalArgumentException("Invalid OpenAI cached rate");
    }

    long maximumCost(int maxOutputTokens) {
        return cost(MAX_INPUT_TOKENS, 0, maxOutputTokens);
    }

    long cost(long inputTokens, long cachedTokens, long outputTokens) {
        BigDecimal inputCost = input.multiply(BigDecimal.valueOf(inputTokens - cachedTokens))
                .add(cached.multiply(BigDecimal.valueOf(cachedTokens)));
        BigDecimal outputCost = output.multiply(BigDecimal.valueOf(outputTokens));
        if (inputTokens > LONG_INPUT_THRESHOLD) {
            inputCost = inputCost.multiply(LONG_INPUT_MULTIPLIER);
            outputCost = outputCost.multiply(LONG_OUTPUT_MULTIPLIER);
        }
        return inputCost.add(outputCost).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    private static void checkRate(BigDecimal rate) {
        if (rate == null || rate.signum() <= 0 || rate.compareTo(BigDecimal.valueOf(1000)) > 0) {
            throw new IllegalArgumentException("Invalid OpenAI token rate");
        }
    }
}
