package io.github.stevdrey.prrevieworchestrator.adapters.operator;

import io.github.stevdrey.prrevieworchestrator.adapters.persistence.JdbcFixWorkerAttempts;
import io.github.stevdrey.prrevieworchestrator.adapters.worker.PodmanFixWorker;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.RepositoryAuthorization;
import io.github.stevdrey.prrevieworchestrator.config.RepositoryAuthorizationConfiguration;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.ports.InstallationAuthorization;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Trusted operator command. No web, scheduler, provider, or GitHub writer beans are loaded. */
public final class FixWorkerCommand {
    private static final String PREFIX = "orchestrator.fix-worker.";

    private FixWorkerCommand() {}

    @EnableAutoConfiguration
    @Import(RepositoryAuthorizationConfiguration.class)
    static class OperatorContext {
        @Bean
        JdbcFixWorkerAttempts fixWorkerAttempts(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
            return new JdbcFixWorkerAttempts(jdbc, transactions);
        }

        @Bean
        InstallationAuthorization fixWorkerAuthorization(JdbcFixWorkerAttempts attempts, Environment environment) {
            return scope -> attempts.operatorAllowed(scope,
                    environment.getRequiredProperty(PREFIX + "operator-id", Long.class));
        }
    }

    public static int run(String[] args, boolean ciRepair) {
        if (args.length != (ciRepair ? 6 : 4) || !args[0].matches("[0-9a-f]{40}|[0-9a-f]{64}")
                || !args[1].matches("[0-9a-f]{64}")) {
            System.err.println(ciRepair
                    ? "USAGE: propose-ci-fix <head-sha> <archive-sha256> <source.tar> <new-patch-file> <observation-uuid> <diagnosis>"
                    : "USAGE: propose-fix <head-sha> <archive-sha256> <source.tar> <new-patch-file>");
            return 2;
        }
        try (var context = new SpringApplicationBuilder(OperatorContext.class).web(WebApplicationType.NONE)
                .registerShutdownHook(false).logStartupInfo(false)
                .properties("spring.flyway.enabled=false", "spring.main.banner-mode=off", "logging.level.root=OFF")
                .run()) {
            var env = context.getEnvironment();
            if (!env.getProperty(PREFIX + "enabled", Boolean.class, false)
                    || ciRepair && !env.getProperty(PREFIX + "ci-repair.enabled", Boolean.class, false)) {
                return report(ProposeFix.Status.DISABLED);
            }
            var permit = Path.of(env.getRequiredProperty(PREFIX + "permit-file"));
            if (!permit.isAbsolute()) throw new IllegalArgumentException("INVALID_FIX_PERMIT_PATH");
            BooleanSupplier enabled = () -> Files.isRegularFile(permit, LinkOption.NOFOLLOW_LINKS);
            if (!enabled.getAsBoolean()) return report(ProposeFix.Status.DISABLED);

            var pr = new PullRequestId(new RepositoryScope(
                    env.getRequiredProperty(PREFIX + "installation-id", Long.class),
                    env.getRequiredProperty(PREFIX + "repository-id", Long.class)),
                    env.getRequiredProperty(PREFIX + "pr-number", Integer.class));
            var approval = new Approval(pr, args[0], env.getRequiredProperty(PREFIX + "operator-id", Long.class),
                    args[1], env.getRequiredProperty(PREFIX + "image-id"));
            var archive = Path.of(args[2]);
            var destination = Path.of(args[3]);
            if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)
                    || !Files.notExists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("INVALID_FIX_ARTIFACT_PATH");
            }
            var auth = context.getBean(RepositoryAuthorization.class);
            var store = context.getBean(JdbcFixWorkerAttempts.class);
            var worker = new PodmanFixWorker(env.getProperty(PREFIX + "timeout-seconds", Integer.class, 60));
            try (var input = Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)) {
                var result = ciRepair
                        ? new ProposeCiFix(auth, store, worker, enabled).execute(ciApproval(env, approval, args), input)
                        : new ProposeFix(auth, store, worker, enabled).execute(approval, input);
                if (result.patch() != null) {
                    if (!enabled.getAsBoolean()) return report(ProposeFix.Status.DISABLED);
                    writePatch(destination, result.patch());
                }
                return report(result.status());
            }
        } catch (AuthorizationDenied denied) {
            return report(ProposeFix.Status.REJECTED);
        } catch (IOException | RuntimeException failure) {
            System.err.println("FIX_WORKER_UNAVAILABLE");
            return 1;
        }
    }

    private static ProposeCiFix.Repair ciApproval(Environment env, Approval approval, String[] args) {
        String ci = PREFIX + "ci-repair.";
        return new ProposeCiFix.Repair(approval, UUID.fromString(args[4]),
                env.getRequiredProperty(ci + "workflow-id", Long.class), ProposeCiFix.Diagnosis.valueOf(args[5]),
                env.getRequiredProperty(ci + "test-profile"), env.getRequiredProperty(ci + "verifier-image-id"),
                Set.of(env.getRequiredProperty(ci + "files", String[].class)));
    }

    private static int report(ProposeFix.Status status) {
        System.out.println(status);
        return status == ProposeFix.Status.PROPOSED || status == ProposeFix.Status.NO_PATCH ? 0 : 1;
    }

    private static void writePatch(Path path, byte[] patch) throws IOException {
        var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        var buffer = ByteBuffer.wrap(patch);
        var output = Files.newByteChannel(path, Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                permissions);
        try (output) {
            while (buffer.hasRemaining()) output.write(buffer);
        } catch (IOException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }
}
