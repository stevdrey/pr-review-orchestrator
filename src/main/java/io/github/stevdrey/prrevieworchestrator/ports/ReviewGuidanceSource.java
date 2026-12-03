package io.github.stevdrey.prrevieworchestrator.ports;

import io.github.stevdrey.prrevieworchestrator.domain.CommitSha;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import java.util.Map;

/**
 * An authorized, read-only snapshot of regular files in the destination repository at the exact base commit.
 * Report remote unavailability as a ReviewRequestFailure with code REMOTE_UNAVAILABLE and preserve authorization failures.
 */
public interface ReviewGuidanceSource {
    Snapshot open(RepositoryScope scope, String baseSha);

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
