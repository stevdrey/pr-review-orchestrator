package io.github.stevdrey.prrevieworchestrator.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Advisory repository text and its metadata-only audit trail. */
public record ReviewGuidance(String baseSha, List<Excerpt> excerpts) {
    public static final int SELECTION_VERSION = 1;

    public ReviewGuidance {
        CommitSha.require(baseSha);
        excerpts = List.copyOf(excerpts);
    }

    public record Excerpt(String path, String blobSha, String text, boolean redacted, boolean truncated) {
        @Override
        public String toString() {
            return "ReviewGuidance.Excerpt[blobSha=" + blobSha + "]";
        }
    }

    public record Provenance(String baseSha, int selectionVersion, List<Source> sources) {
        public Provenance {
            sources = List.copyOf(sources);
        }
    }

    public record Source(String path, String blobSha, String excerptSha256, int excerptBytes,
                         boolean redacted, boolean truncated) {}

    public Provenance provenance() {
        return new Provenance(baseSha, SELECTION_VERSION, excerpts.stream().map(excerpt -> {
            byte[] bytes = excerpt.text().getBytes(StandardCharsets.UTF_8);
            return new Source(excerpt.path(), excerpt.blobSha(), digest(bytes), bytes.length,
                    excerpt.redacted(), excerpt.truncated());
        }).toList());
    }

    private static String digest(byte[] text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }
}
