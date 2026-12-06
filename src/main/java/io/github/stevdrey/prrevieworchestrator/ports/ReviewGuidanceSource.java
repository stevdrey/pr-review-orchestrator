package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.CommitSha;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.util.Collection;
import java.util.Map;

/**
 * An authorized, read-only snapshot of regular files in the destination repository at the exact base commit.
 * Report remote unavailability as a ReviewRequestFailure with code REMOTE_UNAVAILABLE and preserve authorization failures.
 */
public interface ReviewGuidanceSource {
    /**
     * The snapshot's files must include at least the regular files directly in the root, in each ancestor
     * directory of a changed path, in {@code docs/adr} and {@code .github}, and every regular file below
     * {@code .agents/skills}.
     */
    Snapshot open(RepositoryScope scope, String baseSha, Collection<String> changedPaths);

    interface Snapshot extends AutoCloseable {
        Map<String, Blob> files();

        /** Read this snapshot's blob with a bounded response and strict UTF-8 decoding. */
        String read(Blob blob);

        @Override
        void close();
    }

    record Blob(String sha, int bytes) {
        public Blob {
            CommitSha.require(sha);
            if (bytes < 0) throw new IllegalArgumentException("Invalid guidance blob size");
        }
    }
}
