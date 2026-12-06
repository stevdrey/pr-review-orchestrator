package io.github.stevdrey.prrevieworchestrator.adapters.github;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.REMOTE_UNAVAILABLE;

import io.github.stevdrey.prrevieworchestrator.application.RepositoryReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.CommitSha;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

final class GitHubReviewGuidanceSource implements ReviewGuidanceSource {
    private static final Duration READ_WINDOW = Duration.ofSeconds(15);
    private static final int TREE_LIMIT = 2 * 1024 * 1024;
    private static final int BLOB_RESPONSE_LIMIT = 32_768;

    private final GitHubInstallationTokens tokens;
    private final GitHubReviewExchange github;

    GitHubReviewGuidanceSource(GitHubInstallationTokens tokens, URI api) {
        this.tokens = tokens;
        this.github = new GitHubReviewExchange(api);
    }

    @Override
    public Snapshot open(RepositoryScope scope, String baseSha, Collection<String> changedPaths) {
        CommitSha.require(baseSha);
        InstallationToken token;
        try {
            token = tokens.issueNamedContentsRead(scope);
        } catch (IllegalStateException credentialUnavailable) {
            throw unavailable();
        }
        long deadline = System.nanoTime() + READ_WINDOW.toNanos();
        String git = "repos/" + token.repository() + "/git/";
        try {
            var commit = read(scope, token, git + "commits/" + baseSha, deadline, 65_536);
            String treeSha = commit.path("tree").path("sha").asString();
            if (!baseSha.equals(commit.path("sha").asString()) || !CommitSha.isValid(treeSha)) throw unavailable();
            JsonNode tree = null;
            try {
                tree = read(scope, token, git + "trees/" + treeSha + "?recursive=1", deadline, TREE_LIMIT);
            } catch (ReviewRequestFailure oversizedOrUnavailable) {
                // An oversized body is indistinguishable from unavailability; scoped reads decide.
                if (oversizedOrUnavailable.code() != REMOTE_UNAVAILABLE) throw oversizedOrUnavailable;
            }
            var files = new HashMap<String, Blob>();
            var truncated = tree == null ? null : tree.path("truncated");
            if (truncated != null && !truncated.isBoolean()) throw unavailable();
            if (truncated != null && !truncated.asBoolean()) {
                listing(tree, treeSha, "", true, files);
            } else {
                new ScopedTree(scope, token, git, deadline, treeSha, files).load(changedPaths);
            }
            return new GitHubSnapshot(scope, token, git, deadline, Map.copyOf(files));
        } catch (RuntimeException failure) {
            tokens.revoke(token);
            throw failure;
        }
    }

    /** Adds regular files under the prefix and returns subtree SHAs keyed by entry path. */
    private Map<String, String> listing(JsonNode response, String treeSha, String prefix, boolean recursive,
            Map<String, Blob> files) {
        var entries = response.path("tree");
        var truncated = response.path("truncated");
        if (!treeSha.equals(response.path("sha").asString()) || !truncated.isBoolean()
                || truncated.asBoolean() || !entries.isArray()) throw unavailable();
        var subtrees = new HashMap<String, String>();
        var seen = new HashSet<String>();
        for (var entry : entries) {
            var pathNode = entry.path("path");
            String path = pathNode.asString();
            String mode = entry.path("mode").asString();
            String type = entry.path("type").asString();
            if (!pathNode.isString() || path.isEmpty() || !seen.add(path)
                    || !recursive && path.indexOf('/') >= 0) throw unavailable();
            String expectedType;
            switch (mode) {
                case "100644", "100755", "120000" -> expectedType = "blob";
                case "040000" -> expectedType = "tree";
                case "160000" -> expectedType = "commit";
                default -> {
                    // Legacy or unknown modes can never be selected as guidance.
                    continue;
                }
            }
            if (!expectedType.equals(type)) throw unavailable();
            String sha = entry.path("sha").asString();
            if ("040000".equals(mode)) {
                if (!CommitSha.isValid(sha)) throw unavailable();
                subtrees.put(path, sha);
                continue;
            }
            if (!"100644".equals(mode) && !"100755".equals(mode)) continue;
            var size = entry.path("size");
            if (!CommitSha.isValid(sha) || !size.isIntegralNumber() || !size.canConvertToInt() || size.asInt() < 0) {
                throw unavailable();
            }
            var blob = new Blob(sha, size.asInt());
            // An ancestor listing and the complete skills subtree can contain the same file.
            var prior = files.putIfAbsent(prefix + path, blob);
            if (prior != null && !prior.equals(blob)) throw unavailable();
        }
        return subtrees;
    }

    /** Fallback for trees GitHub truncates or that exceed the response bound: read only selectable directories. */
    private final class ScopedTree {
        private final RepositoryScope scope;
        private final InstallationToken token;
        private final String git;
        private final long deadline;
        private final String rootSha;
        private final Map<String, Blob> files;
        private final Map<String, Optional<Map<String, String>>> directories = new HashMap<>();

        private ScopedTree(RepositoryScope scope, InstallationToken token, String git, long deadline, String rootSha,
                Map<String, Blob> files) {
            this.scope = scope;
            this.token = token;
            this.git = git;
            this.deadline = deadline;
            this.rootSha = rootSha;
            this.files = files;
        }

        void load(Collection<String> changedPaths) {
            var wanted = new TreeSet<String>(List.of("", "docs/adr", ".github"));
            for (String path : changedPaths) {
                for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
                    wanted.add(path.substring(0, slash));
                }
            }
            wanted.forEach(this::directory);
            var skills = directory(".agents").map(children -> children.get("skills"));
            if (skills.isPresent()) {
                var tree = read(scope, token, git + "trees/" + skills.get() + "?recursive=1", deadline, TREE_LIMIT);
                listing(tree, skills.get(), ".agents/skills/", true, files);
            }
        }

        private Optional<Map<String, String>> directory(String path) {
            var cached = directories.get(path);
            if (cached != null) return cached;
            Optional<String> sha;
            if (path.isEmpty()) {
                sha = Optional.of(rootSha);
            } else {
                int slash = path.lastIndexOf('/');
                String name = path.substring(slash + 1);
                sha = directory(slash < 0 ? "" : path.substring(0, slash)).map(children -> children.get(name));
            }
            var result = sha.map(tree -> listing(read(scope, token, git + "trees/" + tree, deadline, TREE_LIMIT),
                    tree, path.isEmpty() ? "" : path + "/", false, files));
            directories.put(path, result);
            return result;
        }
    }

    private JsonNode read(RepositoryScope scope, InstallationToken token, String path, long deadline, int limit) {
        try {
            tokens.requireUsable(scope, token);
        } catch (IllegalStateException credentialUnavailable) {
            throw unavailable();
        }
        return github.read(token, path, deadline, limit);
    }

    private ReviewRequestFailure unavailable() {
        return new ReviewRequestFailure(REMOTE_UNAVAILABLE);
    }

    private final class GitHubSnapshot implements Snapshot {
        private final RepositoryScope scope;
        private final InstallationToken token;
        private final String git;
        private final long deadline;
        private final Map<String, Blob> files;
        private final Set<Blob> blobs;
        private boolean closed;

        private GitHubSnapshot(RepositoryScope scope, InstallationToken token, String git, long deadline,
                Map<String, Blob> files) {
            this.scope = scope;
            this.token = token;
            this.git = git;
            this.deadline = deadline;
            this.files = files;
            this.blobs = Set.copyOf(files.values());
        }

        @Override
        public Map<String, Blob> files() {
            return files;
        }

        @Override
        public String read(Blob blob) {
            if (closed || !blobs.contains(blob) || blob.bytes() > RepositoryReviewGuidance.MAX_BLOB_BYTES) {
                throw unavailable();
            }
            var response = GitHubReviewGuidanceSource.this.read(scope, token, git + "blobs/" + blob.sha(),
                    deadline, BLOB_RESPONSE_LIMIT);
            var size = response.path("size");
            var content = response.path("content");
            if (!blob.sha().equals(response.path("sha").asString()) || !size.isIntegralNumber()
                    || !size.canConvertToInt() || size.asInt() != blob.bytes()
                    || !"base64".equals(response.path("encoding").asString()) || !content.isString()) {
                throw unavailable();
            }
            try {
                var bytes = Base64.getDecoder().decode(content.asString().replace("\r", "").replace("\n", ""));
                if (bytes.length != blob.bytes() || !validBlobHash(blob, bytes)) throw unavailable();
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (Exception malformed) {
                throw unavailable();
            }
        }

        private boolean validBlobHash(Blob blob, byte[] bytes) throws java.security.NoSuchAlgorithmException {
            var digest = MessageDigest.getInstance(blob.sha().length() == 40 ? "SHA-1" : "SHA-256");
            digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            return blob.sha().equals(HexFormat.of().formatHex(digest.digest(bytes)));
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                tokens.revoke(token);
            }
        }
    }
}
