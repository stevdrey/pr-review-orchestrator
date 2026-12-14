package io.github.stevdrey.prrevieworchestrator.adapters.worker;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Stage;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the shipped verifier on the bytes and stage names that the launcher sends, without a container. */
class PodmanFixWorkerProtocolTest {
    private static final String LAUNCH = """
            import sys
            from pathlib import Path
            sys.path.insert(0, sys.argv[1])
            import verify_ci_fix as verifier
            verifier.WORKSPACE = Path(sys.argv[2])
            verifier.REPRODUCTION = sys.argv[3]
            sys.argv = ["fix-worker", sys.argv[4]]
            sys.exit(verifier.main())
            """;

    @TempDir Path staging;

    @Test
    void verifierUnderstandsTheStagesAndItsMarkersMapToResults() throws Exception {
        assertEquals(CI_REPRODUCED, verify(Stage.BASELINE, "old", ""));
        assertEquals(NOT_REPRODUCED, verify(Stage.BASELINE, "new", ""));
        assertEquals(CI_VERIFIED, verify(Stage.PATCHED, "old", patch("old", "new")));
        assertEquals(TEST_FAILED, verify(Stage.PATCHED, "new", patch("new", "old")));
    }

    @Test
    void unknownMarkersFailClosed() {
        for (String output : new String[] {"", "CI_PASSED", "CI_PASSED\nCI_FAILED\n", "diff"}) {
            assertEquals(WORKER_FAILED, PodmanFixWorker.verificationResult(Stage.PATCHED,
                    output.getBytes(StandardCharsets.US_ASCII)).status());
        }
    }

    private Status verify(Stage stage, String content, String patch) throws Exception {
        Files.writeString(staging.resolve("value.txt"), content + "\n");
        Path archive = staging.resolve("source.tar");
        run(new ProcessBuilder("tar", "-C", staging.toString(), "--mode=0644", "-cf", archive.toString(), "value.txt"));
        Path recipe = staging.resolve("reproduce-ci");
        Files.writeString(recipe, "#!/bin/sh\ngrep -qx new value.txt\n");
        assertTrue(recipe.toFile().setExecutable(true));
        Path input = staging.resolve("input");
        Files.write(input, PodmanFixWorker.stageInput(Files.readAllBytes(archive), patch.getBytes(StandardCharsets.UTF_8)));

        byte[] output = run(new ProcessBuilder("python3", "-B", "-c", LAUNCH, Path.of("ops/ci-repair").toAbsolutePath().toString(),
                staging.toString(), recipe.toString(), stage.name()).redirectInput(input.toFile()));
        return PodmanFixWorker.verificationResult(stage, output).status();
    }

    private byte[] run(ProcessBuilder command) throws Exception {
        var process = command.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return output;
    }

    private static String patch(String before, String after) {
        return """
                diff --git a/value.txt b/value.txt
                index 3367afd..3e75765 100644
                --- a/value.txt
                +++ b/value.txt
                @@ -1 +1 @@
                -%s
                +%s
                """.formatted(before, after);
    }
}
