package io.github.stevdrey.prrevieworchestrator.application;

import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Defense in depth for credentials recognizable from their format or an explicit assignment. */
public final class ReviewPromptRedaction {
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)");
    private static final Pattern PRIVATE_KEY_MARKER = Pattern.compile("(?i)-----(?:BEGIN|END) [A-Z0-9 ]*PRIVATE KEY-----");
    private static final String SECRET_KEY = "\\b(?:[a-z0-9_.-]{0,80}[_.-])?"
            + "(?:password|passwd|secret[_-]?access[_-]?key|secret|api[_-]?key|token|client[_-]?secret)"
            + "[\"']?[ \\t]*";
    private static final String ASSIGNMENT = SECRET_KEY + "[:=](?![=])[ \\t]*";
    private static final String SPLIT_ASSIGNMENT = SECRET_KEY + "=(?![=])[ \\t]*$";
    private static final String YAML_BLOCK = "^[ \\t]*(?:-[ \\t]+)?[\"']?" + SECRET_KEY
            + ":[ \\t]*(?:[|>](?:[+-][1-9]?|[1-9][+-]?)?)?[ \\t]*(?:#.*)?$";
    private static final Pattern YAML_BLOCK_START = Pattern.compile("(?i)" + YAML_BLOCK);
    private static final Pattern SPLIT_START = Pattern.compile("(?i)" + SPLIT_ASSIGNMENT);
    private static final Pattern BARE_SPLIT_START = Pattern.compile(
            "(?i)^[ \\t]*(?:export[ \\t]+)?[\"']?" + SPLIT_ASSIGNMENT);
    private static final Pattern QUOTED_START = Pattern.compile("(?i)" + ASSIGNMENT + "([\"'`])");
    private static final String PYTHON_STRING_PREFIX = "(?:[rubft]|r[bft]|[bft]r)";
    private static final String TRIPLE_DELIMITER = "(?:\"\"\"|''')";
    private static final String SOURCE_TRIPLE_LITERAL = PYTHON_STRING_PREFIX + "?" + TRIPLE_DELIMITER;
    private static final Pattern SOURCE_TRIPLE_VALUE = Pattern.compile("(?i)" + SOURCE_TRIPLE_LITERAL);
    private static final Pattern SOURCE_TRIPLE_ASSIGNMENT = Pattern.compile("(?i)" + ASSIGNMENT + SOURCE_TRIPLE_LITERAL);
    private static final Pattern TEMPLATE_START = Pattern.compile("(?i)" + ASSIGNMENT + "(`)");
    private static final Pattern SECRET_FORMAT = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:gh[pousr]_[a-z0-9]{12,}|github_pat_[a-z0-9_]{12,}|sk-[a-z0-9_-]{16,}|"
            + "(?:AKIA|ASIA)[A-Z0-9]{16}|xox[baprs]-[a-z0-9-]{12,})|"
            + "\\bbearer[ \\t]+(?=[a-z0-9_./+=~-]*(?:[0-9_+=~]|[./-][a-z0-9_+=~]))[a-z0-9_./+=~-]{8,}|\\b[a-z][a-z0-9+.-]{0,20}://[^\\s/:@]+:[^\\s/@]+@");
    private static final Pattern QUOTED_CREDENTIAL = Pattern.compile("(?i)" + ASSIGNMENT
            + "(?:\"[^\"\\r\\n]+|'[^'\\r\\n]+|`[^`\\r\\n]+)");
    private static final Pattern FLOW_CONFIGURATION = Pattern.compile(
            "^[ \\t]*(?:-[ \\t]+)?(?:[^\\s:#{}\\[\\]][^:#{}\\[\\]]*:[ \\t]*)?[{\\[]");
    private static final String YAML_KEY = "(?:[a-zA-Z0-9_.-]+|'(?:[^']++|'')*+'|\"(?:[^\"\\\\]++|\\\\.)*+\")";
    private static final Pattern YAML_MAPPING = Pattern.compile("^[ \\t]*(?:-[ \\t]+)?" + YAML_KEY + "[ \\t]*:[ \\t]+");
    private static final String YAML_NODE_PROPERTY = "(?:!<[^>]+>|[!&][^\\s,{}\\[\\]]*)";
    private static final String YAML_SPACED_PROPERTY = "(?:" + YAML_NODE_PROPERTY + "[ \\t]+)";
    private static final String YAML_DEFERRED_PROPERTIES = YAML_NODE_PROPERTY
            + "(?:[ \\t]+" + YAML_NODE_PROPERTY + ")*+(?:[ \\t]+(?:#.*)?)?$";
    private static final Pattern YAML_PROPERTIES = Pattern.compile(
            "(?:^|[:{\\[,?])[ \\t]*" + YAML_SPACED_PROPERTY + "++$");
    private static final Pattern YAML_CREDENTIAL_START = Pattern.compile("(?i)" + SECRET_KEY + ":[ \\t]*"
            + "(?:" + YAML_SPACED_PROPERTY + "*+(?=[\"'])|(?=" + YAML_DEFERRED_PROPERTIES + "|$))([\"'!&]|$)");
    private static final Pattern FLOW_SECRET = Pattern.compile(
            "(?i)[{,][ \\t]*[\"']?" + SECRET_KEY + ":[ \\t]*[^\\s},\\]]");
    private static final Pattern CONFIG_ASSIGNMENT = Pattern.compile(
            "(?i)^[ \\t]*(?:export[ \\t]+|-[ \\t]+)?[\"']?" + ASSIGNMENT + "(\\S.*)");
    private static final String IDENTIFIER = "[a-zA-Z_$][a-zA-Z0-9_$]*";
    private static final String REFERENCE = IDENTIFIER + "(?:\\." + IDENTIFIER + ")*";
    private static final String TYPE_ARGUMENT_CHARACTER = "[\\w.$?<>\\[\\],|&* \\t]";
    private static final String TYPE_REFERENCE = REFERENCE + "(?:[ \\t]*<" + TYPE_ARGUMENT_CHARACTER + "+>)?"
            + "(?:[ \\t]*\\[" + TYPE_ARGUMENT_CHARACTER + "*\\])?\\??";
    private static final String TYPE_ANNOTATION = TYPE_REFERENCE + "(?:[ \\t]*[|&][ \\t]*" + TYPE_REFERENCE + ")*+";
    private static final String ANNOTATED_ASSIGNMENT = SECRET_KEY + ":[ \\t]*" + TYPE_ANNOTATION
            + "[ \\t]*=(?![=>])[ \\t]*";
    private static final Pattern DEFERRED_TYPE_DECLARATION = Pattern.compile(
            "(?i)^[ \\t]*(?:export[ \\t]+)?(?:declare[ \\t]+)?(?:const|let|var)[ \\t]+" + SECRET_KEY + ":[ \\t]*$");
    private static final Pattern TYPE_ONLY_CONTINUATION = Pattern.compile(TYPE_ANNOTATION + "[ \\t]*;");
    private static final String SOURCE_OPERATOR =
            "(?::|(?:>>>|>>|<<|\\*\\*|//|&&|\\|\\||\\?\\?|[+*/%&|^@-])?=)(?![=>])";
    private static final String SOURCE_ASSIGNMENT = "(?:" + ANNOTATED_ASSIGNMENT
            + "|" + SECRET_KEY + SOURCE_OPERATOR + "[ \\t]*)";
    private static final Pattern BARE_ANNOTATED_START = Pattern.compile("(?i)^[ \\t]*" + ANNOTATED_ASSIGNMENT);
    private static final Pattern SOURCE_CREDENTIAL_START = Pattern.compile("(?i)" + SOURCE_ASSIGNMENT + "(\\S|$)");
    private static final String EXPRESSION = REFERENCE + "(?:\\([ \\t]*(?:" + REFERENCE
            + "(?:[ \\t]*,[ \\t]*" + REFERENCE + ")*)?[ \\t]*\\))?";
    private static final String REFERENCE_EXPRESSION = EXPRESSION + "(?:[ \\t]*\\+[ \\t]*" + EXPRESSION + ")*+";
    private static final Pattern SOURCE_STATEMENT = Pattern.compile(REFERENCE_EXPRESSION + "[ \\t]*;[ \\t]*(?://.*)?");
    private static final Pattern SOURCE_EXPRESSION = Pattern.compile(REFERENCE_EXPRESSION);
    private static final String CHAIN_MEMBER = IDENTIFIER + "(?:\\([ \\t]*(?:" + EXPRESSION
            + "(?:[ \\t]*,[ \\t]*" + EXPRESSION + ")*)?[ \\t]*\\))?";
    private static final String CHAIN = CHAIN_MEMBER + "(?:[ \\t]*(?:\\?\\.|\\.)[ \\t]*" + CHAIN_MEMBER + ")*+";
    private static final Pattern REFERENCE_CONTINUATION = Pattern.compile(CHAIN + "(?:[ \\t]*\\+[ \\t]*" + CHAIN
            + ")*+[ \\t]*(?:([;,)}\\]])|(?=//|$))");
    private static final Pattern LEADING_OPERATOR = Pattern.compile("[ \\t]*(?:(?:\\?\\.|\\.)(?=[ \\t]*" + IDENTIFIER
            + ")|\\+(?![+=])|-(?![-=])|\\|\\||&&|\\?\\?|[?:])");
    private static final Pattern YAML_FILE = Pattern.compile("(?i)\\.ya?ml$");
    private static final Pattern CONFIG_FILE = Pattern.compile(
            "(?i)(?:^|/)\\.env(?:\\.[^/]+)?$|\\.(?:env|properties|ini|json)$");
    private static final Pattern JAVASCRIPT_FILE = Pattern.compile("(?i)\\.(?:[cm]?[jt]s|[jt]sx)$");
    private static final Pattern JAVASCRIPT_SNIPPET = Pattern.compile(
            "^[ \\t]*(?:const|let|var|export|return|function|throw)\\b");
    private static final Pattern REGEX_PREFIX = Pattern.compile("return|throw|case|yield|await|typeof|void|delete");
    private static final Pattern SOURCE_FILE = Pattern.compile("(?i)\\.(?:java|kt|kts|groovy)$");
    private static final Pattern PYTHON_FILE = Pattern.compile("(?i)\\.py$");
    private enum TextKind {
        YAML, CONFIG, JAVASCRIPT, SOURCE, PYTHON, UNSPECIFIED;

        boolean configuration() {
            return this == YAML || this == CONFIG;
        }

        boolean source() {
            return this == JAVASCRIPT || this == SOURCE || this == PYTHON;
        }
    }
    private enum QuoteSyntax { YAML, JAVASCRIPT, SOURCE, OTHER }
    private enum Redaction { NONE, LINE, BLOCK }
    private enum SourceContinuation { OPERATOR, VALUE, TYPE_ANNOTATION }

    private final String knownSecret;

    public ReviewPromptRedaction(String knownSecret) {
        this.knownSecret = knownSecret;
    }

    public String redact(String text) {
        String masked = PRIVATE_KEY.matcher(text).replaceAll("[REDACTED]");
        if (containsPrivateKeyMarker(masked) || containsAssignmentBlock(masked, TextKind.UNSPECIFIED)) return "[REDACTED]";
        if (knownSecret != null) masked = masked.replace(knownSecret, "[REDACTED]");
        return masked.lines().map(line -> containsSingleLineSecret(line, TextKind.UNSPECIFIED) ? "[REDACTED]" : line)
                .collect(Collectors.joining("\n")) + lineEnding(masked);
    }

    public boolean containsSecret(String text) {
        return containsSecret(text, TextKind.UNSPECIFIED);
    }

    public boolean containsSecretInFile(String path, String text) {
        return containsSecret(text, textKind(path));
    }

    /** Checks formats that still identify a credential when an excerpt starts mid-token. */
    public boolean containsRecognizableSecret(String text) {
        return containsPrivateKeyMarker(text) || knownSecret != null && text.contains(knownSecret)
                || SECRET_FORMAT.matcher(text).find();
    }

    private TextKind textKind(String path) {
        if (YAML_FILE.matcher(path).find()) return TextKind.YAML;
        if (CONFIG_FILE.matcher(path).find()) return TextKind.CONFIG;
        if (JAVASCRIPT_FILE.matcher(path).find()) return TextKind.JAVASCRIPT;
        if (PYTHON_FILE.matcher(path).find()) return TextKind.PYTHON;
        return SOURCE_FILE.matcher(path).find() ? TextKind.SOURCE : TextKind.UNSPECIFIED;
    }

    private boolean containsSecret(String text, TextKind kind) {
        return containsPrivateKeyMarker(text) || containsAssignmentBlock(text, kind)
                || knownSecret != null && text.contains(knownSecret)
                || text.lines().anyMatch(line -> containsSingleLineSecret(line, kind));
    }

    public boolean startsSensitiveBlock(String path, String line) {
        return containsPrivateKeyMarker(line) || startsAssignmentBlock(line, textKind(path));
    }

    public boolean startsSensitiveBlock(String path, String line, IntFunction<String> followingLines) {
        return containsPrivateKeyMarker(line) || hasSensitiveContinuationIn(path, line, followingLines);
    }

    public boolean hasSensitiveContinuation(String path, String line, String continuation) {
        return hasSensitiveContinuationIn(path, line, offset -> offset == 1 ? continuation : null);
    }

    /** Reads successive physical lines by offset. A missing line ends the available source context. */
    public boolean hasSensitiveContinuationIn(String path, String line, IntFunction<String> followingLines) {
        return hasSensitiveContinuation(line, followingLines, textKind(path));
    }

    private boolean hasSensitiveContinuation(String line, IntFunction<String> followingLines, TextKind kind) {
        String continuation = followingLines.apply(1);
        if (kind.configuration() && SPLIT_START.matcher(line).find()
                || kind == TextKind.UNSPECIFIED && BARE_SPLIT_START.matcher(line).find()) return true;
        if (scanCredential(line, kind, followingLines) == Redaction.BLOCK) return true;
        if (kind.source()) return false;
        var assignment = CONFIG_ASSIGNMENT.matcher(line);
        if (!assignment.find() || isSourceExpression(assignment.group(1).stripTrailing(), kind)) return false;
        if (kind == TextKind.UNSPECIFIED
                && SOURCE_TRIPLE_VALUE.matcher(line).region(assignment.start(1), line.length()).lookingAt()
                && quoteSyntax(line, kind) == QuoteSyntax.SOURCE) {
            // The quote scan handles continuations of triple-quoted values.
            return false;
        }
        int valueIndentation = indentation(line);
        if (quoteSyntax(line, kind) == QuoteSyntax.YAML) {
            // A sequence indicator precedes the mapping key, whose column determines scalar indentation.
            if (line.startsWith("- ", valueIndentation) || line.startsWith("-\t", valueIndentation)) {
                int afterIndicator = valueIndentation + 1;
                valueIndentation = afterIndicator + indentation(line.substring(afterIndicator));
            }
            for (int offset = 2; continuation != null && continuation.isBlank(); offset++) {
                continuation = followingLines.apply(offset);
            }
        }
        return line.stripTrailing().endsWith("\\") || continuation != null
                && !continuation.isBlank() && indentation(continuation) > valueIndentation;
    }

    private boolean hasSensitiveSourceContinuation(IntFunction<String> followingLines, QuoteSyntax syntax,
            boolean inComment, SourceContinuation continuation) {
        for (int offset = 1; ; offset++) {
            String line = followingLines.apply(offset);
            if (line == null) return continuation != SourceContinuation.OPERATOR;
            String text = line.stripLeading();
            while (inComment || text.startsWith("/*")) {
                int end = text.indexOf("*/", inComment ? 0 : 2);
                inComment = end < 0;
                if (inComment) break;
                text = text.substring(end + 2).stripLeading();
            }
            if (inComment || text.isEmpty() || text.startsWith("//")
                    || syntax == QuoteSyntax.SOURCE && text.startsWith("#")) continue;
            if (continuation == SourceContinuation.TYPE_ANNOTATION && TYPE_ONLY_CONTINUATION.matcher(text).lookingAt()) {
                return false;
            }
            if (continuation == SourceContinuation.OPERATOR) {
                var operator = LEADING_OPERATOR.matcher(text);
                if (!operator.lookingAt()) return false;
                text = text.substring(operator.end()).strip();
            }
            var runtime = REFERENCE_CONTINUATION.matcher(text);
            // A delimiter ends the current value. The outer scan checks any later property on this line.
            if (!runtime.lookingAt()) return true;
            if (runtime.group(1) != null) return false;
            continuation = SourceContinuation.OPERATOR;
        }
    }

    private int indentation(String line) {
        return line.length() - line.stripLeading().length();
    }

    private boolean startsAssignmentBlock(String line, TextKind kind) {
        return scanCredential(line, kind) == Redaction.BLOCK;
    }

    private Redaction scanCredential(String line, TextKind kind) {
        return scanCredential(line, kind, null);
    }

    private Redaction scanCredential(String line, TextKind kind, IntFunction<String> followingLines) {
        if (YAML_BLOCK_START.matcher(line).find()) return Redaction.BLOCK;
        var syntax = quoteSyntax(line, kind);
        var credentialStart = switch (syntax) {
            case YAML -> YAML_CREDENTIAL_START;
            case SOURCE, JAVASCRIPT -> SOURCE_CREDENTIAL_START;
            case OTHER -> QUOTED_START;
        };
        var result = scanCredential(line, kind, syntax, credentialStart, followingLines);
        if (result != Redaction.NONE || kind != TextKind.UNSPECIFIED || syntax != QuoteSyntax.YAML) return result;
        // An annotated source assignment can also look like a bare YAML key in path-free text.
        if (BARE_ANNOTATED_START.matcher(line).find()) {
            String next = followingLines == null ? null : followingLines.apply(1);
            for (int offset = 2; next != null && (next.isBlank() || next.stripLeading().startsWith("#")); offset++) {
                next = followingLines.apply(offset);
            }
            // A sibling YAML key cannot supply the value of this mapping entry.
            boolean yamlSibling = next != null && indentation(next) <= indentation(line)
                    && YAML_MAPPING.matcher(next).find();
            result = scanCredential(line, kind, QuoteSyntax.SOURCE, SOURCE_CREDENTIAL_START,
                    yamlSibling ? null : followingLines);
            if (result != Redaction.NONE) return result;
        }
        // A path-free mapping or array can also be JavaScript with source escapes or a template literal.
        if (line.endsWith("\\")) return scanCredential(line, kind, QuoteSyntax.JAVASCRIPT, QUOTED_START, followingLines);
        return line.indexOf('`') >= 0
                ? scanCredential(line, kind, QuoteSyntax.JAVASCRIPT, TEMPLATE_START, followingLines) : Redaction.NONE;
    }

    private QuoteSyntax quoteSyntax(String line, TextKind kind) {
        if (kind == TextKind.YAML || kind == TextKind.CONFIG && FLOW_CONFIGURATION.matcher(line).find()
                || kind == TextKind.UNSPECIFIED
                && (YAML_MAPPING.matcher(line).find() || FLOW_CONFIGURATION.matcher(line).find())) return QuoteSyntax.YAML;
        if (kind == TextKind.JAVASCRIPT || kind == TextKind.UNSPECIFIED
                && JAVASCRIPT_SNIPPET.matcher(line).find()) return QuoteSyntax.JAVASCRIPT;
        return kind.configuration() ? QuoteSyntax.OTHER : QuoteSyntax.SOURCE;
    }

    private Redaction scanCredential(String line, TextKind kind, QuoteSyntax syntax, Pattern credentialStart,
            IntFunction<String> followingLines) {
        var assignments = credentialStart.matcher(line);
        boolean hasAssignment = assignments.find();
        var regexKeywords = REGEX_PREFIX.matcher(line);
        int previous = -1;
        boolean regexKeyword = false;
        boolean source = syntax == QuoteSyntax.SOURCE || syntax == QuoteSyntax.JAVASCRIPT;
        boolean cStyleComments = syntax == QuoteSyntax.JAVASCRIPT || kind == TextKind.SOURCE;
        var result = Redaction.NONE;
        for (int i = 0; hasAssignment && i < line.length(); i++) {
            char character = line.charAt(i);
            if (Character.isWhitespace(character)) continue;
            if (syntax == QuoteSyntax.YAML && character == '#'
                    && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return result;
            }

            // The lexer skips matches inside ordinary tokens before scanning a named initializer.
            while (hasAssignment && assignments.start(1) < i) hasAssignment = assignments.find();
            boolean sensitive = hasAssignment && assignments.start(1) == i;
            if (sensitive && source) {
                var initializer = scanSourceExpression(line, i, syntax, followingLines);
                if (initializer == Redaction.BLOCK) return initializer;
                if (initializer == Redaction.LINE) result = initializer;
            }

            if (kind == TextKind.PYTHON && character == '#') return result;
            // Without a file path, only skip a leading line comment for an end-of-line match.
            boolean deferredCommentLabel = syntax == QuoteSyntax.SOURCE && kind == TextKind.UNSPECIFIED
                    && previous < 0 && hasAssignment && assignments.start(1) == line.length();
            if ((cStyleComments || deferredCommentLabel) && line.startsWith("//", i)) return result;
            if (cStyleComments && line.startsWith("/*", i)) {
                int end = line.indexOf("*/", i + 2);
                if (end < 0) return result;
                i = end + 1;
                continue;
            }

            if (syntax == QuoteSyntax.JAVASCRIPT) {
                if (Character.isJavaIdentifierStart(character)) {
                    int end = i + 1;
                    while (end < line.length() && Character.isJavaIdentifierPart(line.charAt(end))) end++;
                    // Member names remain identifiers even when they spell a keyword.
                    regexKeyword = (previous < 0 || ".#".indexOf(line.charAt(previous)) < 0)
                            && regexKeywords.region(i, end).matches();
                    previous = end - 1;
                    i = previous;
                    continue;
                }
                if (character == '/') {
                    int end = javascriptRegexEnd(line, i, previous, regexKeyword);
                    if (end >= 0) {
                        previous = end;
                        i = end;
                        regexKeyword = false;
                        continue;
                    }
                }
            }
            regexKeyword = false;

            if (!isQuote(character)) {
                if (sensitive && syntax == QuoteSyntax.YAML && startsValueToken(line, i, previous, syntax)) {
                    // YAML anchors and tags can introduce a value on a later line.
                    return Redaction.BLOCK;
                }
                previous = i;
                continue;
            }

            boolean startsToken = startsValueToken(line, i, previous, syntax);
            if (!startsToken && (syntax == QuoteSyntax.YAML || !sensitive)) {
                previous = i;
                continue;
            }
            if (sensitive && syntax != QuoteSyntax.SOURCE && line.startsWith("\"\"\"", i)) return Redaction.BLOCK;
            String delimiter = openingDelimiter(line, i, syntax);
            int end = closingQuote(line, i + delimiter.length(), delimiter, syntax == QuoteSyntax.YAML && character == '\'');
            if (end < 0) return sensitive ? Redaction.BLOCK : result;
            previous = end;
            i = end;
        }
        // An empty match at the physical line boundary introduces a value in the following source.
        if (hasAssignment && assignments.start(1) == line.length()) {
            if (syntax == QuoteSyntax.YAML) return Redaction.BLOCK;
            if (source && followingLines != null) {
                var continuation = DEFERRED_TYPE_DECLARATION.matcher(line).matches()
                        ? SourceContinuation.TYPE_ANNOTATION : SourceContinuation.VALUE;
                if (hasSensitiveSourceContinuation(followingLines, syntax, false, continuation)) return Redaction.BLOCK;
            }
        }
        return result;
    }

    private boolean isQuote(char character) {
        return character == '"' || character == '\'' || character == '`';
    }

    private String openingDelimiter(String line, int offset, QuoteSyntax syntax) {
        String quote = String.valueOf(line.charAt(offset));
        if (syntax == QuoteSyntax.SOURCE && line.charAt(offset) != '`') {
            String triple = quote.repeat(3);
            if (line.startsWith(triple, offset)) return triple;
        }
        return quote;
    }

    private boolean mayContinueAfterTripleLiteral(String line, int offset) {
        String suffix = line.substring(offset).stripLeading();
        // Concatenation or an explicit line continuation can extend a closed literal.
        return !suffix.isEmpty() && "#;,)]}".indexOf(suffix.charAt(0)) < 0;
    }

    private Redaction scanSourceExpression(String line, int offset, QuoteSyntax syntax, IntFunction<String> followingLines) {
        boolean pendingOperand = true;
        boolean inComment = false;
        int groupDepth = 0;
        boolean leadingTriple = syntax == QuoteSyntax.SOURCE
                && SOURCE_TRIPLE_VALUE.matcher(line).region(offset, line.length()).lookingAt();
        var result = Redaction.NONE;
        for (int i = offset; i < line.length(); i++) {
            char character = line.charAt(i);
            if (Character.isWhitespace(character)) continue;
            if (line.startsWith("//", i) || syntax == QuoteSyntax.SOURCE && character == '#') break;
            if (line.startsWith("/*", i)) {
                int end = line.indexOf("*/", i + 2);
                if (end < 0) {
                    inComment = true;
                    break;
                }
                i = end + 1;
                continue;
            }
            if (syntax == QuoteSyntax.JAVASCRIPT && character == '/' && pendingOperand) {
                int end = javascriptRegexEnd(line, i, -1, false);
                if (end >= 0) {
                    pendingOperand = false;
                    i = end;
                    continue;
                }
            }
            boolean opensGroup = "([{".indexOf(character) >= 0;
            if (opensGroup) {
                groupDepth++;
            } else if (")]}".indexOf(character) >= 0) {
                if (groupDepth == 0) return pendingOperand ? Redaction.BLOCK : result;
                groupDepth--;
            } else if (groupDepth == 0 && (character == ';' || character == ',')) {
                return pendingOperand ? Redaction.BLOCK : result;
            }
            if (isQuote(character)) {
                String delimiter = openingDelimiter(line, i, syntax);
                int end = closingQuote(line, i + delimiter.length(), delimiter, false);
                if (end < 0) return Redaction.BLOCK;
                if (leadingTriple && groupDepth == 0 && delimiter.length() == 3
                        && mayContinueAfterTripleLiteral(line, end + 1)) return Redaction.BLOCK;
                if (i != offset || end - i + 1 > 2 * delimiter.length()) result = Redaction.LINE;
                i = end;
            } else if (line.startsWith("++", i) || line.startsWith("+=", i)) {
                pendingOperand = false;
                i++;
                continue;
            }
            pendingOperand = "+\\,:?&|".indexOf(character) >= 0 || opensGroup;
        }
        return pendingOperand || groupDepth > 0
                || followingLines != null && hasSensitiveSourceContinuation(followingLines, syntax, inComment,
                        SourceContinuation.OPERATOR)
                ? Redaction.BLOCK : result;
    }

    private boolean startsValueToken(String line, int offset, int previous, QuoteSyntax syntax) {
        if (previous < 0) return true;
        char preceding = line.charAt(previous);
        if (syntax != QuoteSyntax.YAML) return ":=,([{+?-".indexOf(preceding) >= 0;
        if (preceding == ':') {
            // A colon inside a plain scalar is not a separator. Quoted keys also permit JSON spacing.
            int keyEnd = previous - 1;
            while (keyEnd >= 0 && Character.isWhitespace(line.charAt(keyEnd))) keyEnd--;
            return offset > previous + 1 || keyEnd >= 0 && isQuote(line.charAt(keyEnd));
        }
        if ((preceding == '-' || preceding == '?') && offset > previous + 1
                && line.substring(0, previous).isBlank()) return true;
        return ",[{".indexOf(preceding) >= 0 || YAML_PROPERTIES.matcher(line).region(0, offset).find();
    }

    private int javascriptRegexEnd(String line, int slash, int previous, boolean regexKeyword) {
        if (previous >= 0 && "=([{,:;!?&|~^".indexOf(line.charAt(previous)) < 0
                && !regexKeyword) return -1;
        boolean characterClass = false;
        for (int i = slash + 1; i < line.length(); i++) {
            switch (line.charAt(i)) {
                case '\\' -> i++;
                case '[' -> characterClass = true;
                case ']' -> characterClass = false;
                case '/' -> {
                    if (!characterClass) return i;
                }
                default -> { }
            }
        }
        return -1;
    }

    private int closingQuote(String line, int start, String delimiter, boolean yamlSingleQuote) {
        for (int i = start; i < line.length(); i++) {
            char current = line.charAt(i);
            if (current == '\\' && !yamlSingleQuote) {
                i++;
            } else if (line.startsWith(delimiter, i)) {
                // YAML single-quoted values escape a quote by doubling it. Backslashes are literal.
                if (!yamlSingleQuote || i + 1 == line.length() || line.charAt(i + 1) != '\'') {
                    return i + delimiter.length() - 1;
                }
                i++;
            }
        }
        return -1;
    }

    private boolean containsAssignmentBlock(String text, TextKind kind) {
        var lines = text.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int index = i;
            boolean sensitive = i + 1 == lines.size() ? startsAssignmentBlock(line, kind)
                    : hasSensitiveContinuation(line,
                            offset -> index + offset < lines.size() ? lines.get(index + offset) : null, kind);
            if (sensitive) return true;
        }
        return false;
    }

    private boolean containsSingleLineSecret(String line, TextKind kind) {
        if (SECRET_FORMAT.matcher(line).find() || QUOTED_CREDENTIAL.matcher(line).find()) return true;
        if (SOURCE_TRIPLE_ASSIGNMENT.matcher(line).find() && quoteSyntax(line, kind) == QuoteSyntax.SOURCE) return true;
        if ((kind.configuration() || FLOW_CONFIGURATION.matcher(line).find()) && FLOW_SECRET.matcher(line).find()) {
            return true;
        }
        var assignment = CONFIG_ASSIGNMENT.matcher(line);
        if (assignment.find() && !isSourceExpression(assignment.group(1).stripTrailing(), kind)) return true;
        return scanCredential(line, kind) == Redaction.LINE;
    }

    private boolean isSourceExpression(String value, TextKind kind) {
        return !kind.configuration() && (SOURCE_STATEMENT.matcher(value).matches()
                || kind.source() && SOURCE_EXPRESSION.matcher(value).matches());
    }

    private boolean containsPrivateKeyMarker(String text) {
        return PRIVATE_KEY_MARKER.matcher(text).find();
    }

    private String lineEnding(String text) {
        return text.endsWith("\n") || text.endsWith("\r") ? "\n" : "";
    }
}
