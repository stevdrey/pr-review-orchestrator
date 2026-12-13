package io.github.stevdrey.prrevieworchestrator.application;

import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One operator-approved offline attempt for an exact PR head and source archive. */
public final class ProposeFix {
    public static final int MAX_SOURCE_BYTES = 16 * 1024 * 1024;
    public static final int MAX_PATCH_BYTES = 512 * 1024;

    public record Approval(PullRequestId pr, String headSha, long operatorId, String archiveSha256, String imageId) {
        public Approval {
            Objects.requireNonNull(pr);
            if (!headSha.matches("[0-9a-f]{40}|[0-9a-f]{64}") || operatorId <= 0
                    || !archiveSha256.matches("[0-9a-f]{64}") || !imageId.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException("INVALID_FIX_APPROVAL");
            }
        }
    }

    public enum Status {
        DISABLED, REJECTED, NO_PATCH, PROPOSED, STALE, TIMED_OUT, OUTPUT_LIMIT, WORKER_FAILED, CLEANUP_REQUIRED,
        CI_NO_PROGRESS, CI_REPRODUCED, CI_VERIFIED, NOT_REPRODUCED, TEST_FAILED, OUT_OF_SCOPE
    }

    public record Result(Status status, byte[] patch) {
        public Result {
            Objects.requireNonNull(status);
            if ((status == Status.PROPOSED) != (patch != null)
                    || (patch != null && (patch.length == 0 || patch.length > MAX_PATCH_BYTES))) {
                throw new IllegalArgumentException("INVALID_FIX_RESULT");
            }
        }

        public Result(Status status) {
            this(status, null);
        }
    }

    public interface Attempts {
        boolean reserve(UUID id, Approval approval);

        /** Settles the attempt and can discard a proposal when scope or freshness has changed. */
        Status finish(UUID id, Approval approval, Status status, String patchSha256);
    }

    public interface Worker {
        /** An uncertain launch or cleanup must return CLEANUP_REQUIRED. */
        Result run(UUID id, String imageId, byte[] source, BooleanSupplier enabled);
    }

    private final RepositoryAuthorization authorization;
    private final Attempts attempts;
    private final Worker worker;
    private final BooleanSupplier enabled;

    public ProposeFix(RepositoryAuthorization authorization, Attempts attempts, Worker worker,
            BooleanSupplier enabled) {
        this.authorization = authorization;
        this.attempts = attempts;
        this.worker = worker;
        this.enabled = enabled;
    }

    public Result execute(Approval approval, InputStream archive) throws IOException {
        if (!enabled.getAsBoolean()) return new Result(Status.DISABLED);
        authorization.requireAuthorized(approval.pr().scope());
        byte[] source = archive.readNBytes(MAX_SOURCE_BYTES + 1);
        if (source.length == 0 || source.length > MAX_SOURCE_BYTES
                || !sha256(source).equals(approval.archiveSha256())) {
            return new Result(Status.REJECTED);
        }

        UUID id = UUID.randomUUID();
        if (!enabled.getAsBoolean()) return new Result(Status.DISABLED);
        if (!attempts.reserve(id, approval)) return new Result(Status.REJECTED);
        var result = worker.run(id, approval.imageId(), source, enabled);
        if (result.patch() != null && !enabled.getAsBoolean()) result = new Result(Status.DISABLED);
        var patchHash = result.patch() == null ? null : sha256(result.patch());
        var status = attempts.finish(id, approval, result.status(), patchHash);
        if (status != result.status()) return new Result(status);
        // Settlement can block. Its audit describes acceptance, while the permit still governs release.
        return result.patch() != null && !enabled.getAsBoolean() ? new Result(Status.DISABLED) : result;
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
