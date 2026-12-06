package io.github.stevdrey.prrevieworchestrator.adapters.ai;

import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcReviewRequestStore;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcReviewStateStore;
import io.github.stevdrey.prrevieworchestrator.application.MeteredProviderCalls;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.DeepReviewProvider;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "orchestrator.openai-deep-review", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OpenAiDeepReviewConfiguration.Settings.class)
public class OpenAiDeepReviewConfiguration {
    @ConfigurationProperties("orchestrator.openai-deep-review")
    public record Settings(Path apiKeyFile, String billingAccount, LocalDate pricingEffectiveDate,
                           BigDecimal inputRate, BigDecimal cachedInputRate, BigDecimal outputRate,
                           Duration timeout, int maxOutputTokens) {}

    @Bean
    DeepReviewProvider openAiDeepReview(Settings settings, JdbcTemplate jdbc, PlatformTransactionManager manager,
            JdbcReviewStateStore states, MeteredProviderCalls metering, RepositoryAuthorization authorization,
            DeepReviewAuthority authority, ReviewGuidanceSource guidanceSource) {
        var pricing = new OpenAiReviewPricing(settings.pricingEffectiveDate(), settings.inputRate(),
                settings.cachedInputRate(), settings.outputRate());
        var responses = new OpenAiResponses(apiKey(settings.apiKeyFile()), settings.timeout(),
                settings.maxOutputTokens(), pricing);
        return new OpenAiDeepReview(responses, pricing, settings.billingAccount(),
                new JdbcReviewRequestStore(jdbc, manager, states), metering, authorization, authority, guidanceSource);
    }

    private String apiKey(Path file) {
        if (file == null || !Files.isRegularFile(file)) throw new IllegalArgumentException("OpenAI key file is required");
        try (var input = Files.newInputStream(file)) {
            if (Files.size(file) > 514) throw new IllegalArgumentException("Invalid OpenAI key file");
            return new String(input.readNBytes(515), StandardCharsets.UTF_8).strip();
        } catch (IOException failure) {
            throw new IllegalArgumentException("OpenAI key file is unavailable");
        }
    }
}
