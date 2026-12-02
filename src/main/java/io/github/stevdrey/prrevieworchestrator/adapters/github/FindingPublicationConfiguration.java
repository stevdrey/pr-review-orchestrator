package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcFindingPublicationStore;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcManagedBranchGate;
import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcReviewStateStore;
import io.github.stevdrey.prrevieworchestrator.application.AdvanceManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.application.ManagedFindingPublication;
import io.github.stevdrey.prrevieworchestrator.application.PublishReviewFindings;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.domain.ManagedReviewBranch;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.ports.FindingPublicationAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchAuthority;
import io.github.stevdrey.prrevieworchestrator.ports.ManagedBranchGate;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "orchestrator.finding-publication", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(FindingPublicationConfiguration.Settings.class)
public class FindingPublicationConfiguration {
    @ConfigurationProperties("orchestrator.finding-publication")
    public record Settings(long repositoryId, String branch, long publisherInstallationId, long writerAppId,
                           long writerInstallationId, Path writerPrivateKeyFile) {}

    @Bean
    ManagedReviewBranch managedReviewBranch(Settings settings) {
        return new ManagedReviewBranch(settings.repositoryId(), settings.branch());
    }

    @Bean
    ManagedBranchGate managedBranchGate(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        return new JdbcManagedBranchGate(jdbc, manager);
    }

    @Bean
    PublishReviewFindings publishReviewFindings(RepositoryAuthorization authorization,
            FindingPublicationAuthority authority, GitHubInstallationTokens tokens, JdbcTemplate jdbc,
            PlatformTransactionManager manager, JdbcReviewStateStore states, Settings settings, ManagedReviewBranch branch,
            ManagedBranchAuthority protection, ManagedBranchGate gate,
            @Value("${orchestrator.notifications.bot-login:}") String botLogin) {
        var publisher = new RepositoryScope(settings.publisherInstallationId(), branch.repositoryId());
        if (settings.writerAppId() <= 0 || settings.writerInstallationId() == publisher.installationId()) {
            throw new IllegalArgumentException("A separate managed branch writer App is required");
        }
        authorization.requireAllowlisted(publisher);
        var store = new JdbcFindingPublicationStore(jdbc, manager, states);
        var managed = new ManagedFindingPublication(publisher, branch, settings.writerAppId(), protection, gate, store);
        return new PublishReviewFindings(authorization, authority, managed,
                new GitHubFindingReviews(tokens, Clock.systemUTC(), botLogin, branch));
    }

    @Bean
    AdvanceManagedReviewBranch advanceManagedReviewBranch(RepositoryAuthorization authorization, Settings settings,
            ManagedReviewBranch branch, ManagedBranchAuthority authority, ManagedBranchGate gate) {
        var scope = new RepositoryScope(settings.writerInstallationId(), branch.repositoryId());
        authorization.requireAllowlisted(scope);
        if (settings.writerPrivateKeyFile() == null || !Files.isRegularFile(settings.writerPrivateKeyFile())) {
            throw new IllegalArgumentException("A mounted managed branch writer key is required");
        }
        var clock = Clock.systemUTC();
        var jwt = new GitHubAppJwt(Long.toString(settings.writerAppId()), settings.writerPrivateKeyFile(), clock);
        jwt.issue();
        var tokens = new GitHubInstallationTokens(authorization, jwt, clock);
        var writer = new GitHubManagedBranchWriter(branch, scope, tokens, clock, URI.create("https://api.github.com/"));
        return new AdvanceManagedReviewBranch(branch, settings.writerAppId(), scope, authorization, authority,
                gate, writer::advance, writer::confirmApplied);
    }
}
