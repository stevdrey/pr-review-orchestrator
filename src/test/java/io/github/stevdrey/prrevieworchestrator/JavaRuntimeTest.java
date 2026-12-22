package io.github.stevdrey.prrevieworchestrator;

import static io.github.stevdrey.prrevieworchestrator.PrReviewOrchestratorApplication.requirePatchedJava;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

class JavaRuntimeTest {
    @Test
    void actualTestWorkerRunsOnPatchedJava() {
        requirePatchedJava(Runtime.version());
    }

    @ParameterizedTest
    @CsvFileSource(resources = "/java-runtime.csv")
    void applicationMatchesBuildPolicy(String version, boolean accepted) {
        var runtime = Runtime.Version.parse(version);
        if (accepted) {
            requirePatchedJava(runtime);
        } else {
            assertThrows(IllegalStateException.class, () -> requirePatchedJava(runtime));
        }
    }
}
