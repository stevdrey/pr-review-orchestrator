package io.github.stevdrey.prrevieworchestrator.adapters.github;

import io.github.stevdrey.prrevieworchestrator.domain.DeepReview.Location;
import io.github.stevdrey.prrevieworchestrator.domain.DeepReview.Side;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Read single-line anchors from complete GitHub file patches. Context lines are never anchors. */
final class GitHubChangedLines {
    private static final Pattern HUNK = Pattern.compile(
            "^@@ -(\\d{1,10})(?:,(\\d{1,10}))? \\+(\\d{1,10})(?:,(\\d{1,10}))? @@(?: .*)?$");
    private static final String NO_NEWLINE = "\\ No newline at end of file";

    Map<Location, String> read(JsonNode file, String path) {
        var patch = file.path("patch");
        var additions = file.path("additions");
        var deletions = file.path("deletions");
        if (!patch.isString() || !additions.isIntegralNumber() || !additions.canConvertToInt()
                || !deletions.isIntegralNumber() || !deletions.canConvertToInt()) return Map.of();

        var result = new HashMap<Location, String>();
        int added = 0, deleted = 0;
        long left = 0, right = 0, endLeft = 0, endRight = 0;
        boolean inHunk = false, afterLine = false;
        for (String line : patch.asString().split("\n")) {
            if (line.startsWith("@@")) {
                var hunk = HUNK.matcher(line);
                if (!hunk.matches() || left != endLeft || right != endRight) return Map.of();
                long newLeft = Long.parseLong(hunk.group(1));
                long newRight = Long.parseLong(hunk.group(3));
                long leftSize = count(hunk.group(2));
                long rightSize = count(hunk.group(4));
                // An empty range refers to the line preceding the insertion or deletion.
                left = newLeft + (leftSize == 0 ? 1 : 0);
                right = newRight + (rightSize == 0 ? 1 : 0);
                if (left < Math.max(1, endLeft) || right < Math.max(1, endRight)) return Map.of();
                endLeft = left + leftSize;
                endRight = right + rightSize;
                if (endLeft > (long) Integer.MAX_VALUE + 1 || endRight > (long) Integer.MAX_VALUE + 1) return Map.of();
                inHunk = true;
                afterLine = false;
                continue;
            }
            if (afterLine && NO_NEWLINE.equals(line)) {
                afterLine = false;
                continue;
            }
            if (!inHunk || line.isEmpty()) return Map.of();
            switch (line.charAt(0)) {
                case '+' -> {
                    if (right >= endRight) return Map.of();
                    result.put(new Location(path, Side.RIGHT, (int) right++), line.substring(1));
                    added++;
                }
                case '-' -> {
                    if (left >= endLeft) return Map.of();
                    result.put(new Location(path, Side.LEFT, (int) left++), line.substring(1));
                    deleted++;
                }
                case ' ' -> {
                    if (left >= endLeft || right >= endRight) return Map.of();
                    left++;
                    right++;
                }
                default -> { return Map.of(); }
            }
            afterLine = true;
        }
        return left == endLeft && right == endRight && added == additions.intValue() && deleted == deletions.intValue()
                ? result : Map.of();
    }

    private long count(String value) {
        return value == null ? 1 : Long.parseLong(value);
    }
}
