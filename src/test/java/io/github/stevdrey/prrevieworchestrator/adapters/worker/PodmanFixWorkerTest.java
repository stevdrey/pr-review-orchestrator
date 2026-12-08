package io.github.stevdrey.prrevieworchestrator.adapters.worker;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "FIX_WORKER_TEST_IMAGE", matches = "sha256:[0-9a-f]{64}")
class PodmanFixWorkerTest {
    private final PodmanFixWorker worker = new PodmanFixWorker(3);

    @TempDir Path staging;

    @Test
    void streamsOnlyBoundedPatchBytesAndRemovesContainer() throws Exception {
        var result = run("patch", () -> true);
        assertEquals(PROPOSED, result.status());
        assertTrue(new String(result.patch(), StandardCharsets.UTF_8).endsWith("-old\n+new\n"));
        assertEquals(NO_PATCH, run("none", () -> true).status());
        assertEquals(WORKER_FAILED, run("invalid", () -> true).status());
        assertEquals(OUTPUT_LIMIT, run("overflow", () -> true).status());
    }

    @Test
    void stopsAtDeadlineAndWhenOperatorDisablesWorker() throws Exception {
        assertEquals(TIMED_OUT, run("wait", () -> true).status());
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1800);
        assertEquals(DISABLED, run("wait", () -> System.nanoTime() < until).status());
    }

    private ProposeFix.Result run(String source, BooleanSupplier enabled) throws Exception {
        Files.writeString(staging.resolve("mode.txt"), source);
        var archive = new ProcessBuilder("tar", "-C", staging.toString(), "-cf", "-", "mode.txt").start();
        byte[] bytes = archive.getInputStream().readNBytes(ProposeFix.MAX_SOURCE_BYTES + 1);
        assertTrue(archive.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, archive.exitValue());
        var id = UUID.randomUUID();
        var result = worker.run(id, System.getenv("FIX_WORKER_TEST_IMAGE"), bytes, enabled);
        var check = new ProcessBuilder("/usr/bin/podman", "--remote=false", "container", "exists", "pr-fix-" + id)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(check.waitFor(5, TimeUnit.SECONDS));
        assertEquals(1, check.exitValue());
        return result;
    }
}
