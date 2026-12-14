package io.github.stevdrey.prrevieworchestrator.adapters.worker;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;

import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeCiFix.Stage;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Result;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.json.JsonMapper;

/** Local rootless Podman on the dedicated worker host. No archive is unpacked by the host. */
public final class PodmanFixWorker implements ProposeFix.Worker, ProposeCiFix.Worker {
    private static final int CONTROL_SECONDS = 10;
    private static final int CONTROL_BYTES = 4096;
    private static final byte[] EMPTY = {};

    private final int runSeconds;

    public PodmanFixWorker(int runSeconds) {
        if (runSeconds < 1 || runSeconds > 120) throw new IllegalArgumentException("INVALID_WORKER_TIMEOUT");
        this.runSeconds = runSeconds;
    }

    @Override
    public Result run(UUID id, String imageId, byte[] source, BooleanSupplier enabled) {
        return run(id, imageId, source, enabled, null);
    }

    @Override
    public Result run(UUID id, Stage stage, String imageId, byte[] source, byte[] payload, BooleanSupplier enabled) {
        if (source.length > ProposeFix.MAX_SOURCE_BYTES || payload.length > ProposeFix.MAX_PATCH_BYTES) {
            throw new IllegalArgumentException("INVALID_WORKER_INPUT");
        }
        return run(id, imageId, stageInput(source, payload), enabled, stage);
    }

    static byte[] stageInput(byte[] source, byte[] payload) {
        return ByteBuffer.allocate(Integer.BYTES + source.length + payload.length)
                .putInt(source.length).put(source).put(payload).array();
    }

    private Result run(UUID id, String imageId, byte[] input, BooleanSupplier enabled, Stage stage) {
        if (!imageId.matches("sha256:[0-9a-f]{64}")
                || (stage == null && input.length > ProposeFix.MAX_SOURCE_BYTES)) {
            throw new IllegalArgumentException("INVALID_WORKER_INPUT");
        }
        var probe = invoke(List.of("info", "--format", "{{.Host.CgroupsVersion}}/{{json .Host.Security}}"),
                EMPTY, CONTROL_BYTES, CONTROL_SECONDS, enabled);
        if (probe.failure() != null) return new Result(probe.failure());
        Path seccomp = seccompProfile(probe.output());
        if (seccomp == null) return new Result(WORKER_FAILED);

        String name = "pr-fix-" + id;
        Path hooks;
        try {
            hooks = Files.createTempDirectory("pr-fix-no-hooks-");
        } catch (IOException failure) {
            return new Result(WORKER_FAILED);
        }
        try {
            return inContainer(name, imageId, hooks, seccomp, input, enabled, stage);
        } finally {
            try {
                Files.deleteIfExists(hooks);
            } catch (IOException ignored) {
                // The directory contains no job data and is never mounted.
            }
        }
    }

    private Path seccompProfile(byte[] output) {
        var report = new String(output, StandardCharsets.UTF_8).strip();
        if (!report.startsWith("v2/")) return null;
        try {
            var security = JsonMapper.shared().readTree(report.substring("v2/".length()));
            if (!security.path("rootless").asBoolean(false) || !security.path("seccompEnabled").asBoolean(false)
                    || !(security.path("selinuxEnabled").asBoolean(false)
                        || security.path("apparmorEnabled").asBoolean(false))) return null;
            Path profile = Path.of(security.path("seccompProfilePath").asString(""));
            return profile.isAbsolute() && Files.isRegularFile(profile) ? profile : null;
        } catch (RuntimeException invalidProbe) {
            return null;
        }
    }

    private Result inContainer(String name, String imageId, Path hooks, Path seccomp, byte[] input,
            BooleanSupplier enabled, Stage stage) {
        boolean verification = stage == Stage.BASELINE || stage == Stage.PATCHED;
        var args = new ArrayList<>(createArgs(name, imageId, hooks, seccomp));
        if (stage != null) args.add(stage.name());
        var created = invoke(args, EMPTY, CONTROL_BYTES, CONTROL_SECONDS, enabled);
        if (!created.stopped()) return new Result(CLEANUP_REQUIRED);
        // The attached input is a binary archive and must reach the worker unchanged.
        var execution = created.failure() == null
                ? invoke(List.of("--hooks-dir=" + hooks, "start", "--attach", "--interactive", "--detach-keys=", "--sig-proxy=false", name),
                        input, verification ? CONTROL_BYTES : ProposeFix.MAX_PATCH_BYTES, runSeconds, enabled)
                : created;
        // Kill and remove by the reserved name even if attach failed or the client was interrupted.
        boolean interrupted = Thread.interrupted();
        CommandResult removed;
        try {
            removed = invoke(List.of("--hooks-dir=" + hooks, "rm", "--force", "--ignore", "--time=0", name),
                    EMPTY, CONTROL_BYTES, CONTROL_SECONDS, () -> true);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (!execution.stopped() || removed.failure() != null) return new Result(CLEANUP_REQUIRED);
        if (execution.failure() != null) return new Result(execution.failure());
        if (verification) return verificationResult(stage, execution.output());
        return execution.output().length == 0 ? new Result(NO_PATCH) : new Result(PROPOSED, execution.output());
    }

    static Result verificationResult(Stage stage, byte[] output) {
        return new Result(switch (new String(output, StandardCharsets.US_ASCII)) {
            case "CI_FAILED\n" -> stage == Stage.BASELINE ? CI_REPRODUCED : TEST_FAILED;
            case "CI_PASSED\n" -> stage == Stage.BASELINE ? NOT_REPRODUCED : CI_VERIFIED;
            default -> WORKER_FAILED;
        });
    }

    private List<String> createArgs(String name, String imageId, Path hooks, Path seccomp) {
        return List.of("--hooks-dir=" + hooks, "create", "--name=" + name, "--pull=never", "--interactive",
                "--network=none", "--no-hosts", "--ipc=none", "--pid=private",
                "--userns=auto", "--user=65532:65532", "--privileged=false", "--cap-drop=all",
                "--security-opt=no-new-privileges",
                "--security-opt=seccomp=" + seccomp,
                "--cgroups=enabled", "--cgroupns=private", "--cpus=1", "--memory=512m", "--memory-swap=512m",
                "--pids-limit=64", "--ulimit=core=0:0", "--timeout=" + runSeconds,
                "--read-only", "--read-only-tmpfs=false", "--image-volume=ignore",
                "--tmpfs=/workspace:rw,nodev,nosuid,size=64m,mode=1777",
                "--tmpfs=/tmp:rw,nodev,nosuid,noexec,size=16m,mode=1777",
                "--unsetenv-all", "--http-proxy=false", "--env=HOME=/workspace", "--env=TMPDIR=/tmp",
                "--env=PATH=/usr/local/bin:/usr/bin:/bin", "--passwd=false",
                "--systemd=false", "--sdnotify=ignore", "--no-healthcheck", "--restart=no", "--log-driver=none",
                "--workdir=/workspace", "--entrypoint=/usr/local/bin/fix-worker", imageId);
    }

    private CommandResult invoke(List<String> args, byte[] input, int outputLimit, int seconds,
            BooleanSupplier enabled) {
        if (!enabled.getAsBoolean()) return CommandResult.failed(DISABLED, true);
        var command = new ArrayList<>(List.of("/usr/bin/podman", "--remote=false", "--default-mounts-file=/dev/null"));
        command.addAll(args);
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var environment = builder.environment();
        var runtime = environment.get("XDG_RUNTIME_DIR");
        environment.clear();
        // Podman also imports bind mounts and privilege defaults from containers.conf.
        environment.put("CONTAINERS_CONF", "/dev/null");
        environment.put("HOME", System.getProperty("user.home"));
        environment.put("PATH", "/usr/bin:/bin");
        if (runtime != null) {
            environment.put("XDG_RUNTIME_DIR", runtime);
            environment.put("DBUS_SESSION_BUS_ADDRESS", "unix:path=" + runtime + "/bus");
        }

        // Start the launcher deadline before Podman can start its own native container timer.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        Process process;
        try {
            process = builder.start();
        } catch (IOException failure) {
            return CommandResult.failed(WORKER_FAILED, true);
        }
        var writer = new FutureTask<Void>(() -> {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input);
            }
            return null;
        });
        var reader = new FutureTask<>(() -> {
            try (var stdout = process.getInputStream()) {
                return stdout.readNBytes(outputLimit + 1);
            }
        });
        Thread.startVirtualThread(writer);
        Thread.startVirtualThread(reader);

        Status failure = WORKER_FAILED;
        boolean interrupted = false;
        try {
            while (enabled.getAsBoolean()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                boolean exited = process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)),
                        TimeUnit.NANOSECONDS);
                // Podman can report the native timeout as a nonzero exit during the last wait.
                if (System.nanoTime() - deadline >= 0) break;
                if (reader.isDone() && reader.get().length > outputLimit) {
                    failure = OUTPUT_LIMIT;
                    break;
                }
                if (exited && reader.isDone() && writer.isDone()) {
                    // A worker that exits 0 may stop reading stdin early, so a broken pipe is not a failure.
                    if (process.exitValue() != 0) return CommandResult.failed(WORKER_FAILED, true);
                    return new CommandResult(reader.get(), null, true);
                }
            }
            if (failure != OUTPUT_LIMIT) failure = enabled.getAsBoolean() ? TIMED_OUT : DISABLED;
        } catch (InterruptedException stop) {
            interrupted = true;
        } catch (ExecutionException ioFailure) {
            // Abort and discard subprocess diagnostics and incomplete output.
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            writer.cancel(true);
            reader.cancel(true);
        }
        boolean stopped = !process.isAlive();
        try {
            if (!stopped) stopped = process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException stop) {
            interrupted = true;
        }
        if (interrupted) Thread.currentThread().interrupt();
        return CommandResult.failed(failure, stopped);
    }

    private record CommandResult(byte[] output, Status failure, boolean stopped) {
        private static CommandResult failed(Status failure, boolean stopped) {
            return new CommandResult(null, failure, stopped);
        }
    }
}
