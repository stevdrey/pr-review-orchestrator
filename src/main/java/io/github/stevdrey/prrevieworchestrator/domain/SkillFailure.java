package io.github.stevdrey.prrevieworchestrator.domain;

/** Stable registry and resolution failures. Never include skill text, remote responses or nested causes. */
public final class SkillFailure extends RuntimeException {
    public enum Code {
        SOURCE_DENIED, SOURCE_UNAVAILABLE, INVALID_DESCRIPTOR, DIGEST_MISMATCH,
        DUPLICATE_SKILL, VERSION_CONFLICT, VERSION_NOT_FOUND,
        MODE_DENIED, MAPPING_MISSING, CAPABILITY_UNVERIFIED, UNSUPPORTED_CAPABILITY
    }

    private final Code code;

    public SkillFailure(Code code) {
        super(code.name(), null, false, false);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
