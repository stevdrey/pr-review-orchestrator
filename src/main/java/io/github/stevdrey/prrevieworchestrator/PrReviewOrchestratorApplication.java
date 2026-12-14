package io.github.stevdrey.prrevieworchestrator;

import io.github.stevdrey.prrevieworchestrator.adapters.operator.FixWorkerCommand;
import io.github.stevdrey.prrevieworchestrator.adapters.operator.RepositoryPolicyCommand;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PrReviewOrchestratorApplication {
    public static void main(String[] args) {
        try {
            requirePatchedJava(Runtime.version());
        } catch (IllegalStateException unsupported) {
            System.err.println("UNSUPPORTED_JAVA_RUNTIME: " + unsupported.getMessage());
            System.exit(1);
            return;
        }
        if (args.length > 0 && ("propose-fix".equals(args[0]) || "propose-ci-fix".equals(args[0]))) {
            System.exit(FixWorkerCommand.run(Arrays.copyOfRange(args, 1, args.length), "propose-ci-fix".equals(args[0])));
            return;
        }
        if (args.length > 0 && "repository-policy".equals(args[0])) {
            System.exit(RepositoryPolicyCommand.run(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        SpringApplication.run(PrReviewOrchestratorApplication.class, args);
    }

    // Packaged services and operator commands can start without Gradle.
    static void requirePatchedJava(Runtime.Version version) {
        var minimum = Runtime.Version.parse("27.0.1.1+4");
        if (version.feature() != 27 || version.pre().isPresent() || version.compareToIgnoreOptional(minimum) < 0) {
            throw new IllegalStateException("CVE-2026-114938 requires stable Java 27 >= " + minimum
                    + ". Current runtime is " + version);
        }
    }
}
