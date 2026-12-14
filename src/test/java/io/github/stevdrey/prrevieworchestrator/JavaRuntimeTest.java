package io.github.stevdrey.prrevieworchestrator;

import static io.github.stevdrey.prrevieworchestrator.PrReviewOrchestratorApplication.requirePatchedJava;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JavaRuntimeTest {
    @Test
    void actualTestWorkerRunsOnPatchedJava() {
        requirePatchedJava(Runtime.version());
    }

    @ParameterizedTest
    @ValueSource(strings = {"27+35", "27.0.1+99", "27.0.1.1", "27.0.1.1+3", "27.0.2-ea+5", "28+1"})
    void rejectsOldIncompletePrereleaseAndOtherFeatureVersions(String version) {
        var runtime = Runtime.Version.parse(version);
        assertThrows(IllegalStateException.class, () -> requirePatchedJava(runtime));
    }

    @ParameterizedTest
    @ValueSource(strings = {"27.0.1.1+4", "27.0.1.1+4-vendor", "27.0.1.1+10", "27.0.2+1"})
    void acceptsFixedAndLaterStableJava27Builds(String version) {
        requirePatchedJava(Runtime.Version.parse(version));
    }
}
