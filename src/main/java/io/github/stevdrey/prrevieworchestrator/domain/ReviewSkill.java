package io.github.stevdrey.prrevieworchestrator.domain;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** One immutable catalog revision. Trust and mappings come from an authorized source, never from PR text. */
public record ReviewSkill(Key key, String description, Source source, Trust trust, String sha256,
        Set<Mode> modes, Map<Target, HostedReference> mappings) {
    private static final Pattern ID = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}");

    public enum Trust { ADVISORY_ONLY, APPROVED_FOR_ISOLATION }
    public enum Mode { ADVISORY_TEXT, LOCAL_DIRECTORY, HOSTED_REFERENCE }

    public record Key(String id, String version) {
        public Key {
            if (!isValidId(id)) throw new IllegalArgumentException("Invalid skill ID");
            requireVersion(version);
        }
    }

    public sealed interface Source permits Catalog, RepositoryBase, Hosted {}

    public record Catalog(String name) implements Source {
        public Catalog {
            if (!isValidId(name)) throw new IllegalArgumentException("Invalid catalog name");
        }
    }

    /** The ID determines the regular file .agents/skills/&lt;id&gt;/SKILL.md at this destination commit. */
    public record RepositoryBase(RepositoryScope scope, String baseSha) implements Source {
        public RepositoryBase {
            Objects.requireNonNull(scope);
            CommitSha.require(baseSha);
        }
    }

    public record Hosted(Target target) implements Source {
        public Hosted {
            Objects.requireNonNull(target);
        }
    }

    /** Runtime names distinguish different interfaces of the same provider. */
    public record Target(String provider, String runtime) {
        public Target {
            if (provider == null || !provider.matches("[a-z0-9_-]{1,32}")
                    || runtime == null || !runtime.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
                throw new IllegalArgumentException("Invalid skill target");
            }
        }
    }

    /** Provider IDs and versions are opaque, case-sensitive tokens scoped to a target. */
    public record HostedReference(String id, String version) {
        public HostedReference {
            if (id == null || !TOKEN.matcher(id).matches()) {
                throw new IllegalArgumentException("Invalid hosted skill ID");
            }
            requireVersion(version);
        }

        @Override public String toString() {
            return "HostedReference[redacted]";
        }
    }

    public ReviewSkill {
        Objects.requireNonNull(key);
        Objects.requireNonNull(source);
        Objects.requireNonNull(trust);
        modes = Set.copyOf(modes);
        mappings = Map.copyOf(mappings);
        if (description == null || description.isBlank() || description.length() > 1024
                || description.codePoints().anyMatch(Character::isISOControl)
                || sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid skill metadata");
        }
        if (modes.isEmpty() || (trust == Trust.ADVISORY_ONLY && !modes.equals(Set.of(Mode.ADVISORY_TEXT)))
                || (source instanceof RepositoryBase && trust != Trust.ADVISORY_ONLY)) {
            throw new IllegalArgumentException("Invalid skill execution constraints");
        }
        boolean hasMappings = !mappings.isEmpty();
        if (modes.contains(Mode.HOSTED_REFERENCE) != hasMappings
                || source instanceof Hosted hosted && (!modes.equals(Set.of(Mode.HOSTED_REFERENCE))
                    || !mappings.keySet().equals(Set.of(hosted.target())))) {
            throw new IllegalArgumentException("Inconsistent hosted skill mappings");
        }
    }

    /** Shared with the repository guidance map. IDs are never trimmed or case-folded. */
    public static boolean isValidId(String id) {
        return id != null && id.length() <= 64 && ID.matcher(id).matches();
    }

    private static void requireVersion(String version) {
        if (version == null || !TOKEN.matcher(version).matches() || "latest".equalsIgnoreCase(version)
                || "head".equalsIgnoreCase(version) || "default".equalsIgnoreCase(version)) {
            throw new IllegalArgumentException("Expected a pinned skill version");
        }
    }

    /** Verify the entire source artifact before redaction, excerpting or staging. */
    public void verifyContent(byte[] artifact) {
        if (artifact == null || artifact.length == 0 || !sha256.equals(Sha256.hex(artifact))) {
            throw new SkillFailure(SkillFailure.Code.DIGEST_MISMATCH);
        }
    }

    @Override public String toString() {
        return "ReviewSkill[key=" + key + ", trust=" + trust + "]";
    }
}
