package io.github.stevdrey.prrevieworchestrator.application;

import static io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure.Code.HUMAN_INTERVENTION_REQUIRED;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewGuidance;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewRequestFailure;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource;
import io.github.stevdrey.prrevieworchestrator.ports.ReviewGuidanceSource.Snapshot;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Selects Markdown guidance without resolving links, executing skills, or consulting the PR head. */
public final class RepositoryReviewGuidance {
    static final String SKILL_MAP = ".github/review-skills.json";
    public static final int MAX_BLOB_BYTES = 16_384;
    private static final int MAX_CANDIDATES = 32;
    private static final int MAX_RULES = 32;
    private static final int MAX_EXCERPT_BYTES = 4_096;
    private static final Pattern SKILL = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern ADR = Pattern.compile("docs/adr/[0-9]{4}-[a-z0-9-]+\\.md");
    private static final String STATUS_LABEL = "\\*\\*Status(?::\\*\\*|\\*\\*:?)";
    private static final Pattern STATUS = Pattern.compile(STATUS_LABEL);
    private static final Pattern ACCEPTED = Pattern.compile(STATUS_LABEL + "[ \\t]+Accepted(?:[ .(].*)?");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final ReviewGuidanceSource source;
    private final ReviewPromptRedaction redaction;

    public RepositoryReviewGuidance(ReviewGuidanceSource source, ReviewPromptRedaction redaction) {
        this.source = source;
        this.redaction = redaction;
    }

    public ReviewGuidance load(DeepReview.Input input) {
        var changed = input.diff().stream().filter(line -> line.change() != DeepReview.Change.CONTEXT)
                .map(line -> line.location().path()).distinct().sorted().toList();
        try (var snapshot = source.open(input.pr().scope(), input.baseSha(), changed)) {
            var files = snapshot.files();
            var agents = agentPaths(changed, files.keySet());
            var adrs = files.keySet().stream().filter(path -> ADR.matcher(path).matches()).sorted().toList();
            var skills = files.containsKey(SKILL_MAP) ? skillPaths(read(snapshot, SKILL_MAP), changed) : List.<String>of();
            // ADRs share the remaining read allowance instead of counting toward the cap.
            if (agents.size() + skills.size() > MAX_CANDIDATES || !files.keySet().containsAll(skills)) {
                throw unsupported();
            }
            var excerpts = new ArrayList<ReviewGuidance.Excerpt>();
            // Fill budgets from the closest AGENTS file and the newest ADR, then present in precedence order.
            excerpts.addAll(select(snapshot, agents.reversed(), agents, 4_096, false, agents.size()));
            excerpts.addAll(select(snapshot, adrs.reversed(), adrs, 12_288, true,
                    MAX_CANDIDATES - agents.size() - skills.size()));
            excerpts.addAll(select(snapshot, skills, skills, 4_096, false, skills.size()));
            return new ReviewGuidance(input.baseSha(), excerpts);
        }
    }

    private List<String> agentPaths(List<String> changed, Set<String> files) {
        var paths = new TreeSet<String>(Comparator.comparingInt((String path) -> path.split("/").length)
                .thenComparing(Comparator.naturalOrder()));
        if (files.contains("AGENTS.md")) paths.add("AGENTS.md");
        for (String path : changed) {
            if (!safePath(path)) continue;
            for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
                String candidate = path.substring(0, slash) + "/AGENTS.md";
                if (files.contains(candidate)) paths.add(candidate);
            }
        }
        return List.copyOf(paths);
    }

    private List<String> skillPaths(String manifest, List<String> changed) {
        try {
            var rules = JSON.readTree(manifest);
            if (!rules.isArray() || rules.size() > MAX_RULES) throw unsupported();
            var matches = new TreeSet<String>();
            for (var rule : rules) {
                var skill = rule.path("skill");
                var prefix = rule.path("prefix");
                if (!rule.isObject() || rule.size() != 2 || !skill.isString() || !prefix.isString()) throw unsupported();
                String name = skill.asString();
                String scope = prefix.asString();
                if (name.length() > 64 || !SKILL.matcher(name).matches() || !(scope.isEmpty() || safePath(scope))) {
                    throw unsupported();
                }
                if (changed.stream().anyMatch(path -> scope.isEmpty() || path.equals(scope) || path.startsWith(scope + "/"))) {
                    matches.add(".agents/skills/" + name + "/SKILL.md");
                }
            }
            return List.copyOf(matches);
        } catch (RuntimeException invalid) {
            throw unsupported();
        }
    }

    private boolean safePath(String path) {
        return path.length() <= 1024 && path.indexOf('\\') < 0 && path.codePoints().noneMatch(Character::isISOControl)
                && List.of(path.split("/", -1)).stream()
                        .noneMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."));
    }

    /** Reads in priority order, omits documents past the budget, and returns kept excerpts in presentation order. */
    private List<ReviewGuidance.Excerpt> select(Snapshot snapshot, List<String> priority, List<String> presentation,
            int budget, boolean acceptedOnly, int readLimit) {
        var kept = new ArrayList<ReviewGuidance.Excerpt>();
        int reads = 0;
        for (String path : priority) {
            if (budget < 4 || reads >= readLimit) break;
            if (redaction.containsSecret(path)) throw unsupported();
            reads++;
            String raw = read(snapshot, path);
            if (acceptedOnly && !accepted(raw)) continue;
            String redacted = redaction.redact(raw);
            String excerpt = fit(redacted, MAX_EXCERPT_BYTES);
            int bytes = excerpt.getBytes(StandardCharsets.UTF_8).length;
            if (excerpt.isBlank() || bytes > budget) continue;
            budget -= bytes;
            kept.add(new ReviewGuidance.Excerpt(path, snapshot.files().get(path).sha(), excerpt,
                    redaction.containsSecret(raw), excerpt.length() != redacted.length()));
        }
        kept.sort(Comparator.comparingInt(excerpt -> presentation.indexOf(excerpt.path())));
        return kept;
    }

    private boolean accepted(String text) {
        // Only a single status line in the header is authoritative for selection.
        var header = text.split("\n##[ \\t]", 2)[0];
        var statuses = header.lines().filter(line -> STATUS.matcher(line).lookingAt()).toList();
        return statuses.size() == 1 && ACCEPTED.matcher(statuses.getFirst()).matches();
    }

    private String read(Snapshot snapshot, String path) {
        var blob = snapshot.files().get(path);
        if (blob.bytes() > MAX_BLOB_BYTES) throw unsupported();
        var text = snapshot.read(blob);
        if (text.getBytes(StandardCharsets.UTF_8).length != blob.bytes() || text.indexOf('\0') >= 0
                || text.startsWith("version https://git-lfs.github.com/spec/v1")) throw unsupported();
        return text;
    }

    private String fit(String text, int budget) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= budget) return text;
        while (budget > 0 && (bytes[budget] & 0xc0) == 0x80) budget--;
        return new String(bytes, 0, budget, StandardCharsets.UTF_8);
    }

    private ReviewRequestFailure unsupported() {
        return new ReviewRequestFailure(HUMAN_INTERVENTION_REQUIRED);
    }
}
