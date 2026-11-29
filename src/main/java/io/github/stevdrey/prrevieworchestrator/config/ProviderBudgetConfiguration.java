package io.github.stevdrey.prrevieworchestrator.config;

import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcProviderBudget;
import io.github.stevdrey.prrevieworchestrator.application.MeteredProviderCalls;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.ports.ProviderBudget;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class ProviderBudgetConfiguration {
    @Bean
    ProviderBudget providerBudget(JdbcTemplate jdbc, PlatformTransactionManager manager, RepositoryAuthorization authorization) {
        return new JdbcProviderBudget(jdbc, manager, authorization);
    }

    @Bean
    MeteredProviderCalls meteredProviderCalls(ProviderBudget budget) {
        return new MeteredProviderCalls(budget);
    }
}
