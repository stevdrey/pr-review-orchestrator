package io.github.stevdrey.prrevieworchestrator.adapters.worker;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
        byte[] binary = new byte[128 * 1024];
        Arrays.fill(binary, (byte) 0xa5);
        binary[0] = 0;
        Files.write(staging.resolve("source.bin"), binary);
        Files.writeString(staging.resolve("source.sha256"), ProposeFix.sha256(binary) + "  source.bin\n");
        var result = run("patch", () -> true, "source.bin", "source.sha256");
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

    @Test
    void acceptsASuccessfulWorkerThatReadsOnlyTheArchiveHeader() throws Exception {
        Files.write(staging.resolve("unused.bin"), new byte[4 * 1024 * 1024]);
        Files.createFile(staging.resolve("early-no-patch"));
        Files.createFile(staging.resolve("early-patch"));
        assertEquals(NO_PATCH, runArchive(() -> true, "early-no-patch", "unused.bin").status());
        var result = runArchive(() -> true, "early-patch", "unused.bin");
        assertEquals(PROPOSED, result.status());
        assertTrue(new String(result.patch(), StandardCharsets.UTF_8).endsWith("-old\n+new\n"));
    }

    private ProposeFix.Result run(String source, BooleanSupplier enabled, String... extraFiles) throws Exception {
        Files.writeString(staging.resolve("mode.txt"), source);
        var files = new ArrayList<>(List.of("mode.txt"));
        files.addAll(List.of(extraFiles));
        return runArchive(enabled, files.toArray(String[]::new));
    }

    private ProposeFix.Result runArchive(BooleanSupplier enabled, String... extraFiles) throws Exception {
        var tar = new ArrayList<>(List.of("tar", "-C", staging.toString(), "-cf", "-"));
        tar.addAll(List.of(extraFiles));
        var archive = new ProcessBuilder(tar).start();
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
