package io.github.stevdrey.prrevieworchestrator.application;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Accepts a strict subset of Git diffs for edits to allowlisted regular text files. */
final class ScopedTextPatch {
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*(/[A-Za-z0-9_][A-Za-z0-9_.-]*)*");
    private static final String HASH = "[0-9a-f]{7,64}";
    private static final Pattern INDEX = Pattern.compile("index " + HASH + "\\.\\." + HASH + " 100644");
    private static final Pattern FILE = Pattern.compile("diff --git a/(\\S+) b/\\1");
    private static final Pattern HUNK = Pattern.compile(
            "@@ -[0-9]{1,9}(?:,([0-9]{1,9}))? \\+[0-9]{1,9}(?:,([0-9]{1,9}))? @@(?: .*)?");

    private ScopedTextPatch() {}

    static boolean validPath(String path) {
        return path.length() <= 240 && PATH.matcher(path).matches();
    }

    static boolean allowed(byte[] bytes, Set<String> files) {
        String patch;
        try {
            patch = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            return false;
        }
        if (!patch.endsWith("\n") || patch.indexOf('\0') >= 0 || patch.indexOf('\r') >= 0) return false;

        String[] lines = patch.split("\n", -1);
        var seen = new HashSet<String>();
        int line = 0;
        while (line < lines.length - 1) {
            var file = FILE.matcher(lines[line++]);
            if (!file.matches()) return false;
            String path = file.group(1);
            if (!files.contains(path) || !seen.add(path) || line + 3 >= lines.length
                    || !INDEX.matcher(lines[line++]).matches()
                    || !lines[line++].equals("--- a/" + path) || !lines[line++].equals("+++ b/" + path)) return false;

            int firstHunk = line;
            while (line < lines.length - 1 && lines[line].startsWith("@@ ")) {
                line = endOfHunk(lines, line);
                if (line < 0) return false;
            }
            if (line == firstHunk) return false;
        }
        return !seen.isEmpty();
    }

    private static int endOfHunk(String[] lines, int line) {
        var hunk = HUNK.matcher(lines[line++]);
        if (!hunk.matches()) return -1;
        int oldLines = hunk.group(1) == null ? 1 : Integer.parseInt(hunk.group(1));
        int newLines = hunk.group(2) == null ? 1 : Integer.parseInt(hunk.group(2));
        boolean edited = false;
        while (oldLines > 0 || newLines > 0) {
            if (line == lines.length - 1 || lines[line].isEmpty()) return -1;
            switch (lines[line++].charAt(0)) {
                case ' ' -> { oldLines--; newLines--; }
                case '-' -> { oldLines--; edited = true; }
                case '+' -> { newLines--; edited = true; }
                default -> { return -1; }
            }
            if (oldLines < 0 || newLines < 0) return -1;
        }
        return edited ? line : -1;
    }
}
