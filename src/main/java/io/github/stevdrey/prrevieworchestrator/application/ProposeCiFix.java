package io.github.stevdrey.prrevieworchestrator.application;

import static io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status.*;

import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Approval;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Result;
import io.github.stevdrey.prrevieworchestrator.application.ProposeFix.Status;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One explicitly approved repair of a journaled workflow failure, with offline reproduction. */
public final class ProposeCiFix {
    public enum Diagnosis { TEST_FAILURE, BUILD_FAILURE }
    public enum Stage { PROPOSE, BASELINE, PATCHED }
    public enum Admission { RESERVED, REJECTED, CI_NO_PROGRESS }

    public record Repair(Approval source, UUID observation, long workflowId, Diagnosis diagnosis,
            String testProfile, String verifierImage, Set<String> files) {
        public Repair {
            Objects.requireNonNull(source);
            Objects.requireNonNull(observation);
            Objects.requireNonNull(diagnosis);
            files = Set.copyOf(files);
            if (workflowId <= 0 || !testProfile.matches("[a-z][a-z0-9_-]{0,47}")
                    || !verifierImage.matches("sha256:[0-9a-f]{64}") || verifierImage.equals(source.imageId())
                    || files.isEmpty() || files.size() > 16 || !files.stream().allMatch(ScopedTextPatch::validPath)) {
                throw new IllegalArgumentException("INVALID_CI_REPAIR_APPROVAL");
            }
        }

        private String diagnosisKey() {
            return workflowId + "\n" + diagnosis + "\n" + testProfile + "\n";
        }

        public String fingerprint() {
            return ProposeFix.sha256(diagnosisKey().getBytes(StandardCharsets.US_ASCII));
        }

        public String scopeHash() {
            return ProposeFix.sha256(paths().getBytes(StandardCharsets.US_ASCII));
        }

        private String paths() {
            return String.join("\n", files.stream().sorted().toList()) + "\n";
        }

        private byte[] task() {
            // Only approved structured values cross the worker boundary. No log excerpts.
            return (source.headSha() + "\n" + diagnosisKey() + paths()).getBytes(StandardCharsets.US_ASCII);
        }
    }

    public interface Attempts {
        Admission reserve(UUID id, Repair repair);

        Status finish(UUID id, Repair repair, Status status, String patchSha256);
    }

    public interface Worker {
        /** Each call starts a fresh sandbox. Uncertain cleanup must return CLEANUP_REQUIRED. */
        Result run(UUID id, Stage stage, String image, byte[] source, byte[] payload, BooleanSupplier enabled);
    }

    private final RepositoryAuthorization authorization;
    private final Attempts attempts;
    private final Worker worker;
    private final BooleanSupplier enabled;

    public ProposeCiFix(RepositoryAuthorization authorization, Attempts attempts, Worker worker, BooleanSupplier enabled) {
        this.authorization = authorization;
        this.attempts = attempts;
        this.worker = worker;
        this.enabled = enabled;
    }

    public Result execute(Repair repair, InputStream archive) throws IOException {
        if (!enabled.getAsBoolean()) return new Result(DISABLED);
        var source = repair.source();
        authorization.requireAuthorized(source.pr().scope());
        byte[] bytes = archive.readNBytes(ProposeFix.MAX_SOURCE_BYTES + 1);
        if (bytes.length == 0 || bytes.length > ProposeFix.MAX_SOURCE_BYTES
                || !ProposeFix.sha256(bytes).equals(source.archiveSha256())) return new Result(REJECTED);

        UUID id = UUID.randomUUID();
        if (!enabled.getAsBoolean()) return new Result(DISABLED);
        switch (attempts.reserve(id, repair)) {
            case REJECTED -> { return new Result(REJECTED); }
            case CI_NO_PROGRESS -> { return new Result(CI_NO_PROGRESS); }
            case RESERVED -> { }
        }

        var result = testProposal(id, repair, bytes);
        if (result.patch() != null && !enabled.getAsBoolean()) result = new Result(DISABLED);
        var patchHash = result.patch() == null ? null : ProposeFix.sha256(result.patch());
        var status = attempts.finish(id, repair, result.status(), patchHash);
        if (status != result.status()) return new Result(status);
        return result.patch() != null && !enabled.getAsBoolean() ? new Result(DISABLED) : result;
    }

    private Result testProposal(UUID id, Repair repair, byte[] source) {
        var baseline = worker.run(id, Stage.BASELINE, repair.verifierImage(), source, new byte[0], enabled);
        if (baseline.status() != CI_REPRODUCED) return failedVerification(baseline, NOT_REPRODUCED);
        if (!enabled.getAsBoolean()) return new Result(DISABLED);

        var result = worker.run(id, Stage.PROPOSE, repair.source().imageId(), source, repair.task(), enabled);
        if (result.status() != PROPOSED) {
            return result.status() == NO_PATCH ? result : failedVerification(result, WORKER_FAILED);
        }
        if (!ScopedTextPatch.allowed(result.patch(), repair.files())) return new Result(OUT_OF_SCOPE);
        if (!enabled.getAsBoolean()) return new Result(DISABLED);

        var patched = worker.run(id, Stage.PATCHED, repair.verifierImage(), source, result.patch(), enabled);
        return patched.status() == CI_VERIFIED ? result : failedVerification(patched, TEST_FAILED);
    }

    private Result failedVerification(Result result, Status expectedFailure) {
        return switch (result.status()) {
            case DISABLED, TIMED_OUT, OUTPUT_LIMIT, WORKER_FAILED, CLEANUP_REQUIRED -> result;
            default -> result.status() == expectedFailure ? result : new Result(WORKER_FAILED);
        };
    }
}
