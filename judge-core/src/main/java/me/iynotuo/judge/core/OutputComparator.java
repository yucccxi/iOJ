package me.iynotuo.judge.core;

/**
 * Output comparison for problems without a custom checker.
 *
 * <p>The comparison is line based and then token based. Each line keeps its leading and interior
 * spaces, only trailing spaces are removed, and the line is split on the single space character while
 * empty tokens are preserved. Tabs are ordinary token content, not separators. Trailing blank lines are
 * ignored. Two lines must contain the same number of tokens; otherwise the answer is wrong.</p>
 *
 * <p>The first mismatch is reported as a one-based global token index, counting every token on every
 * line including empty tokens.</p>
 */
public final class OutputComparator {

    private OutputComparator() {
    }

    /**
     * Tells whether the two outputs are equivalent under the token comparison rules.
     *
     * @param expected official answer; {@code null} is treated as empty
     * @param actual   contestant output; {@code null} is treated as empty
     * @return {@code true} when both outputs contain the same token sequence
     */
    public static boolean matches(String expected, String actual) {
        return firstMismatch(expected, actual) == null;
    }

    /**
     * Finds the first token difference between the official answer and the contestant output.
     *
     * @param expected official answer; {@code null} is treated as empty
     * @param actual   contestant output; {@code null} is treated as empty
     * @return the first mismatch, or {@code null} when the outputs are equivalent
     */
    public static Mismatch firstMismatch(String expected, String actual) {
        String expectedText = normalize(expected);
        String actualText = normalize(actual);
        LineReader expectedLines = new LineReader(expectedText, contentEnd(expectedText));
        LineReader actualLines = new LineReader(actualText, contentEnd(actualText));
        int tokenBase = 0;

        while (expectedLines.hasNext() && actualLines.hasNext()) {
            expectedLines.advance();
            actualLines.advance();

            TokenLine expectedLine = TokenLine.of(expectedText,
                    expectedLines.start(), expectedLines.end());
            TokenLine actualLine = TokenLine.of(actualText,
                    actualLines.start(), actualLines.end());

            Mismatch mismatch = compareLines(expectedLine, actualLine, tokenBase);
            if (mismatch != null) {
                return mismatch;
            }
            tokenBase += expectedLine.count;
        }

        if (expectedLines.hasNext()) {
            return firstExtraToken(expectedText, expectedLines, tokenBase, true);
        }
        if (actualLines.hasNext()) {
            return firstExtraToken(actualText, actualLines, tokenBase, false);
        }
        return null;
    }

    /**
     * A single token difference.
     *
     * @param index         one-based global token position
     * @param actualToken   contestant token, {@code null} when the contestant output has no such token;
     *                      an empty string represents an empty token
     * @param expectedToken official token, {@code null} when the official answer has no such token;
     *                      an empty string represents an empty token
     */
    public record Mismatch(int index, String actualToken, String expectedToken) {
    }

    private static Mismatch compareLines(TokenLine expected, TokenLine actual, int tokenBase) {
        int common = Math.min(expected.count, actual.count);
        TokenCursor expectedCursor = new TokenCursor(expected.text, expected.start, expected.end);
        TokenCursor actualCursor = new TokenCursor(actual.text, actual.start, actual.end);

        for (int i = 0; i < common; i++) {
            expectedCursor.next();
            actualCursor.next();
            if (!tokenEquals(expected.text, expectedCursor.start(), expectedCursor.end(),
                    actual.text, actualCursor.start(), actualCursor.end())) {
                return new Mismatch(tokenBase + i + 1,
                        tokenText(actual.text, actualCursor.start(), actualCursor.end()),
                        tokenText(expected.text, expectedCursor.start(), expectedCursor.end()));
            }
        }

        if (expected.count == actual.count) {
            return null;
        }
        if (expected.count > actual.count) {
            return new Mismatch(tokenBase + common + 1, null, expected.tokenAt(common));
        }
        return new Mismatch(tokenBase + common + 1, actual.tokenAt(common), null);
    }

    private static Mismatch firstExtraToken(String text, LineReader lines, int tokenBase,
                                            boolean expectedSide) {
        while (lines.hasNext()) {
            lines.advance();
            TokenLine line = TokenLine.of(text, lines.start(), lines.end());
            if (line.count == 0) {
                continue;
            }
            String token = line.tokenAt(0);
            return expectedSide
                    ? new Mismatch(tokenBase + 1, null, token)
                    : new Mismatch(tokenBase + 1, token, null);
        }
        return null;
    }

    private static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (text.indexOf('\r') < 0) {
            return text;
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * Returns the exclusive end offset of the last line that contains a non-space character.
     * Trailing blank lines and trailing spaces are therefore not read at all.
     */
    private static int contentEnd(String text) {
        int end = text.length();
        while (end > 0) {
            int lineStart = text.lastIndexOf('\n', end - 1) + 1;
            int index = end - 1;
            while (index >= lineStart && text.charAt(index) == ' ') {
                index--;
            }
            if (index >= lineStart) {
                return index + 1;
            }
            end = lineStart > 0 ? lineStart - 1 : 0;
        }
        return 0;
    }

    private static boolean tokenEquals(String left, int leftStart, int leftEnd,
                                       String right, int rightStart, int rightEnd) {
        int length = leftEnd - leftStart;
        if (length != rightEnd - rightStart) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (left.charAt(leftStart + i) != right.charAt(rightStart + i)) {
                return false;
            }
        }
        return true;
    }

    private static String tokenText(String text, int start, int end) {
        return text.substring(start, end);
    }

    /**
     * Iterates over the lines of one output, stopping before the trailing blank lines.
     */
    private static final class LineReader {

        private final String text;
        private final int contentEnd;
        private int position;
        private int start;
        private int end;

        private LineReader(String text, int contentEnd) {
            this.text = text;
            this.contentEnd = contentEnd;
        }

        private boolean hasNext() {
            return position < contentEnd;
        }

        private void advance() {
            start = position;
            int newline = text.indexOf('\n', position);
            if (newline < 0 || newline > contentEnd) {
                end = contentEnd;
                position = contentEnd + 1;
            } else {
                end = newline;
                position = newline + 1;
            }
        }

        private int start() {
            return start;
        }

        private int end() {
            return end;
        }
    }

    /**
     * One line with trailing spaces removed and its token count.
     */
    private static final class TokenLine {

        private final String text;
        private final int start;
        private final int end;
        private final int count;

        private TokenLine(String text, int start, int end, int count) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.count = count;
        }

        private static TokenLine of(String text, int start, int lineEnd) {
            int end = lineEnd;
            while (end > start && text.charAt(end - 1) == ' ') {
                end--;
            }
            int count = 0;
            if (start < end) {
                count = 1;
                for (int i = start; i < end; i++) {
                    if (text.charAt(i) == ' ') {
                        count++;
                    }
                }
            }
            return new TokenLine(text, start, end, count);
        }

        private String tokenAt(int index) {
            int position = start;
            for (int i = 0; i < index; i++) {
                position = text.indexOf(' ', position) + 1;
            }
            int space = text.indexOf(' ', position);
            int tokenEnd = space < 0 || space > end ? end : space;
            return text.substring(position, tokenEnd);
        }
    }

    /**
     * Iterates over the tokens of one trimmed line, preserving empty tokens.
     */
    private static final class TokenCursor {

        private final String text;
        private final int end;
        private int nextStart;
        private int start;
        private int tokenEnd;

        private TokenCursor(String text, int start, int end) {
            this.text = text;
            this.end = end;
            this.nextStart = start < end ? start : -1;
        }

        private boolean next() {
            if (nextStart < 0) {
                return false;
            }
            start = nextStart;
            int index = start;
            while (index < end && text.charAt(index) != ' ') {
                index++;
            }
            tokenEnd = index;
            nextStart = index < end ? index + 1 : -1;
            return true;
        }

        private int start() {
            return start;
        }

        private int end() {
            return tokenEnd;
        }
    }
}
