package com.arthur.jdragresume.common;

import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class LogSafeTests {
    private static final String PHONE = "13812345678";
    private static final String EMAIL = "arthur@example.com";
    private static final String MESSAGE = "简历正文 " + PHONE + " " + EMAIL;

    @Test
    void describesTypeCodeOwnFrameAndCauseWithoutAnyMessage() {
        BusinessException ex = failInOwnCode();
        String line = LogSafe.describe(ex);

        assertTrue(line.contains("type=BusinessException"), line);
        assertTrue(line.contains("code=AI_REQUEST_FAILED"), line);
        assertTrue(line.matches(".*at=LogSafeTests\\.failInOwnCode:\\d+.*"), line);
        assertTrue(line.contains("cause=IllegalStateException"), line);
        assertFalse(line.contains(PHONE), line);
        assertFalse(line.contains(EMAIL), line);
        assertFalse(line.contains("简历正文"), line);
        assertFalse(line.contains("cause message"), line);
    }

    @Test
    void plainExceptionsAndFramesOutsideOurCodeStaySafe() {
        RuntimeException ex = new RuntimeException(MESSAGE);
        ex.setStackTrace(new StackTraceElement[] {new StackTraceElement("java.util.Objects", "requireNonNull", null, 1)});
        String line = LogSafe.describe(ex);
        assertEquals("type=RuntimeException at=unknown", line);
        assertEquals("type=null", LogSafe.describe(null));
    }

    @Test
    void ownFrameIsTakenFromTheCauseWhenTheOuterExceptionHasNone() {
        RuntimeException outer = new RuntimeException(MESSAGE, failInOwnCode());
        outer.setStackTrace(new StackTraceElement[0]);
        String line = LogSafe.describe(outer);
        assertTrue(line.matches(".*at=LogSafeTests\\.failInOwnCode:\\d+.*"), line);
        assertFalse(line.contains(PHONE), line);
    }

    /**
     * Exceptions are never logged as objects or messages. Keep this map empty unless a specific
     * production file genuinely requires an exemption; each entry must state the review reason.
     */
    private static final Map<String, String> LOG_EXCEPTION_ALLOWLIST = Map.of();

    @Test
    void allProductionClassesNeverLogExceptionObjectsOrMessages() throws IOException {
        Path root = Path.of("src/main");
        List<String> violations = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (LOG_EXCEPTION_ALLOWLIST.containsKey(relative)) {
                    assertFalse(LOG_EXCEPTION_ALLOWLIST.get(relative).isBlank(),
                            "Whitelist entries require an explicit reason: " + relative);
                    continue;
                }
                violations.addAll(unsafeLogCalls(relative, Files.readString(file)));
            }
        }
        assertEquals(List.of(), violations);
    }

    @Test
    void scanCatchesDirectThrowableArgumentsAndExceptionMessages() {
        String bad = """
                class Example {
                    void run() {
                        try { throw new RuntimeException(); }
                        catch (RuntimeException ex) {
                            log.error("failed {}", ex);
                            log.warn("detail {}", ex.getMessage());
                        }
                    }
                }
                """;
        assertEquals(2, unsafeLogCalls("Example.java", bad).size());

        String safe = """
                class Example {
                    void run() {
                        try { throw new RuntimeException(); }
                        catch (RuntimeException ex) {
                            log.error("failed {}", LogSafe.describe(ex));
                        }
                    }
                }
                """;
        assertEquals(List.of(), unsafeLogCalls("Example.java", safe));
    }

    private static List<String> unsafeLogCalls(String file, String source) {
        Pattern logCall = Pattern.compile(
                "\\b(?:log|logger)\\.(?:trace|debug|info|warn|error)\\((.*?)\\);",
                Pattern.DOTALL);
        // Include caught exceptions and Throwable/Exception-typed method parameters.
        Pattern throwableDeclaration = Pattern.compile(
                "\\b(?:Throwable|\\w*Exception|\\w*Error)\\s+(\\w+)\\b");
        Set<String> throwableNames = new HashSet<>();
        Matcher declarations = throwableDeclaration.matcher(source);
        while (declarations.find()) throwableNames.add(declarations.group(1));

        List<String> violations = new ArrayList<>();
        Matcher calls = logCall.matcher(source);
        while (calls.find()) {
            String args = calls.group(1).replaceAll(
                    "LogSafe\\.describe\\(\\s*\\w+\\s*\\)", "SAFE");
            boolean unsafe = args.contains(".getMessage()") || args.contains(".getLocalizedMessage()")
                    || args.contains(".printStackTrace()");
            for (String name : throwableNames) {
                if (List.of(args.split(",")).stream().map(String::strip).anyMatch(name::equals)
                        || Pattern.compile("\\+\\s*" + Pattern.quote(name) + "\\b|\\b"
                                + Pattern.quote(name) + "\\s*\\+").matcher(args).find()) {
                    unsafe = true;
                }
            }
            if (unsafe) violations.add(file + ": " + calls.group().strip());
        }
        return violations;
    }

    private static BusinessException failInOwnCode() {
        BusinessException ex = new BusinessException("AI_REQUEST_FAILED", MESSAGE);
        ex.initCause(new IllegalStateException("cause message " + PHONE));
        return ex;
    }

    @Test
    void businessExceptionDefaultsNullOrBlankCodeAndPreservesCause() {
        assertEquals(BusinessException.DEFAULT_CODE, new BusinessException((String) null, "msg").getCode());
        assertEquals(BusinessException.DEFAULT_CODE, new BusinessException("  ", "msg").getCode());
        assertEquals(BusinessException.DEFAULT_CODE, new BusinessException((ErrorCode) null, "msg").getCode());
        IllegalStateException cause = new IllegalStateException("root");
        BusinessException wrapped = new BusinessException((String) null, "msg", cause);
        assertEquals(BusinessException.DEFAULT_CODE, wrapped.getCode());
        assertSame(cause, wrapped.getCause());
        BusinessException typedWrapped = new BusinessException(ErrorCode.AI_REQUEST_ERROR, "msg", cause);
        assertEquals("AI_REQUEST_ERROR", typedWrapped.getCode());
        assertSame(cause, typedWrapped.getCause());
    }

    @Test
    void allProductionCatchBlocksPreserveCaughtExceptionAsCauseInBusinessException() throws IOException {
        Path root = Path.of("src/main");
        List<String> violations = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                violations.addAll(missingCauseInCatch(relative, Files.readString(file)));
            }
        }
        assertEquals(List.of(), violations);
    }

    @Test
    void catchScannerFlagsBusinessExceptionMissingCauseAndAcceptsForwardedCause() {
        String bad = """
                class Example {
                    void run() {
                        try {
                            call();
                        } catch (java.io.IOException | IllegalStateException ex) {
                            if (true) {
                                throw new BusinessException("AI_REQUEST_ERROR", "failed");
                            }
                        }
                    }
                }
                """;
        assertEquals(1, missingCauseInCatch("Example.java", bad).size());

        String good = """
                class Example {
                    void run() {
                        try {
                            call();
                        } catch (java.io.IOException ex) {
                            throw new BusinessException("AI_REQUEST_ERROR", "failed", ex);
                        }
                        throw new BusinessException("VALIDATION_ERROR", "outside catch");
                    }
                }
                """;
        assertEquals(List.of(), missingCauseInCatch("Example.java", good));
    }

    private static List<String> missingCauseInCatch(String file, String rawSource) {
        String masked = maskCommentsAndLiterals(rawSource);
        List<String> violations = new ArrayList<>();
        record CatchScope(int braceDepth, String varName) {}
        List<CatchScope> catchStack = new ArrayList<>();
        int braceDepth = 0;

        for (int i = 0; i < masked.length(); i++) {
            char c = masked.charAt(i);
            if (c == '{') {
                braceDepth++;
                continue;
            }
            if (c == '}') {
                braceDepth--;
                while (!catchStack.isEmpty() && catchStack.getLast().braceDepth() > braceDepth) {
                    catchStack.removeLast();
                }
                continue;
            }
            if (matchesKeywordAt(masked, i, "catch")) {
                int openParen = skipWhitespace(masked, i + 5);
                if (openParen < masked.length() && masked.charAt(openParen) == '(') {
                    int closeParen = findMatchingParen(masked, openParen);
                    int openBrace = closeParen > 0 ? skipWhitespace(masked, closeParen + 1) : -1;
                    if (closeParen > openParen && openBrace < masked.length() && masked.charAt(openBrace) == '{') {
                        String params = masked.substring(openParen + 1, closeParen).strip();
                        String varName = lastIdentifier(params);
                        braceDepth++;
                        catchStack.add(new CatchScope(braceDepth, varName));
                        i = openBrace;
                        continue;
                    }
                }
            }
            if (!catchStack.isEmpty() && matchesKeywordAt(masked, i, "new")) {
                int afterNew = skipWhitespace(masked, i + 3);
                if (matchesKeywordAt(masked, afterNew, "BusinessException")) {
                    int openParen = skipWhitespace(masked, afterNew + "BusinessException".length());
                    if (openParen < masked.length() && masked.charAt(openParen) == '(') {
                        int closeParen = findMatchingParen(masked, openParen);
                        if (closeParen > openParen) {
                            List<String> args = splitTopLevelArgs(masked.substring(openParen + 1, closeParen));
                            String expectedVar = catchStack.getLast().varName();
                            boolean hasCause = args.size() >= 3
                                    && !args.get(2).strip().equals("null")
                                    && (expectedVar == null || args.get(2).matches("(?s).*\\b" + Pattern.quote(expectedVar) + "\\b.*"));
                            if (!hasCause) {
                                int line = (int) rawSource.substring(0, i).lines().count();
                                violations.add(file + ":" + line);
                            }
                        }
                    }
                }
            }
        }
        return violations;
    }

    private static String maskCommentsAndLiterals(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        while (i < source.length()) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                out.append("  ");
                i += 2;
                while (i < source.length() && source.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
            } else if (c == '/' && next == '*') {
                out.append("  ");
                i += 2;
                while (i < source.length()) {
                    char ch = source.charAt(i);
                    out.append(ch == '\n' ? '\n' : ' ');
                    if (ch == '*' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                        out.append(' ');
                        i += 2;
                        break;
                    }
                    i++;
                }
            } else if (c == '"' && next == '"' && i + 2 < source.length() && source.charAt(i + 2) == '"') {
                out.append("\"  ");
                i += 3;
                while (i < source.length()) {
                    char ch = source.charAt(i);
                    out.append(ch == '\n' ? '\n' : ' ');
                    if (ch == '"' && i + 2 < source.length() && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                        out.append("  ");
                        i += 3;
                        break;
                    }
                    i++;
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                out.append(quote);
                i++;
                while (i < source.length()) {
                    char ch = source.charAt(i);
                    if (ch == '\\' && i + 1 < source.length()) {
                        out.append("  ");
                        i += 2;
                    } else if (ch == quote) {
                        out.append(quote);
                        i++;
                        break;
                    } else {
                        out.append(ch == '\n' ? '\n' : ' ');
                        i++;
                    }
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean matchesKeywordAt(String s, int index, String word) {
        if (index < 0 || index + word.length() > s.length()) return false;
        if (!s.regionMatches(index, word, 0, word.length())) return false;
        boolean leftOk = index == 0 || !Character.isJavaIdentifierPart(s.charAt(index - 1));
        int end = index + word.length();
        boolean rightOk = end == s.length() || !Character.isJavaIdentifierPart(s.charAt(end));
        return leftOk && rightOk;
    }

    private static int skipWhitespace(String s, int index) {
        while (index < s.length() && Character.isWhitespace(s.charAt(index))) index++;
        return index;
    }

    private static int findMatchingParen(String s, int openIndex) {
        int depth = 0;
        for (int i = openIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    private static List<String> splitTopLevelArgs(String argsText) {
        List<String> args = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < argsText.length(); i++) {
            char c = argsText.charAt(i);
            if (c == '(' || c == '[' || c == '{') depth++;
            else if (c == ')' || c == ']' || c == '}') depth--;
            else if (c == ',' && depth == 0) {
                args.add(argsText.substring(start, i));
                start = i + 1;
            }
        }
        if (!argsText.substring(start).isBlank()) {
            args.add(argsText.substring(start));
        }
        return args;
    }

    private static String lastIdentifier(String params) {
        Matcher m = Pattern.compile("([A-Za-z_$][A-Za-z0-9_$]*)\\s*$").matcher(params);
        return m.find() ? m.group(1) : null;
    }
}
