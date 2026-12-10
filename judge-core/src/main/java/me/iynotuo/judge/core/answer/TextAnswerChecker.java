package me.iynotuo.judge.core.answer;

import me.iynotuo.judge.core.JudgeTestcase;
import me.iynotuo.judge.core.OutputComparator;

import java.nio.file.Path;

/**
 * Default answer checker: compares the contestant output with the official answer using
 * {@link OutputComparator}. Each line is split on single spaces, empty tokens are preserved and
 * trailing spaces are ignored. A mismatch reports the first differing token.
 */
public class TextAnswerChecker implements AnswerChecker {

    private static final String ACCEPTED_MESSAGE = "congratulations!";
    private static final int TOKEN_DISPLAY_LIMIT = 200;
    private static final int MESSAGE_LIMIT = 1024;

    @Override
    public String name() {
        return "text";
    }

    @Override
    public Verdict verify(JudgeTestcase testCase, String contestantOutput, Path workDir) {
        OutputComparator.Mismatch mismatch =
                OutputComparator.firstMismatch(testCase.output(), contestantOutput);
        if (mismatch == null) {
            return Verdict.accepted(ACCEPTED_MESSAGE);
        }
        return Verdict.wrongAnswer(format(mismatch));
    }

    /**
     * Formats the first mismatch into the message stored with the test case.
     *
     * @param mismatch first token difference; never {@code null}
     * @return the formatted message, truncated to the database column width
     */
    private String format(OutputComparator.Mismatch mismatch) {
        String message = "Wrong answer at token " + mismatch.index()
                + ": contestant output: " + displayToken(mismatch.actualToken())
                + ", expected: " + displayToken(mismatch.expectedToken());
        return truncateMessage(message);
    }

    private String displayToken(String token) {
        if (token == null) {
            return "<missing>";
        }
        if (token.isEmpty()) {
            return "<empty>";
        }
        if (token.length() <= TOKEN_DISPLAY_LIMIT) {
            return token;
        }
        return truncateSafely(token, TOKEN_DISPLAY_LIMIT) + "...";
    }

    private String truncateMessage(String message) {
        if (message.length() <= MESSAGE_LIMIT) {
            return message;
        }
        return truncateSafely(message, MESSAGE_LIMIT);
    }

    /**
     * Truncates text without splitting a surrogate pair.
     *
     * @param text  text to truncate
     * @param limit maximum number of UTF-16 chars
     * @return the prefix of at most {@code limit} chars
     */
    private String truncateSafely(String text, int limit) {
        if (limit >= text.length()) {
            return text;
        }
        if (limit <= 0) {
            return "";
        }
        if (Character.isHighSurrogate(text.charAt(limit - 1))
                && Character.isLowSurrogate(text.charAt(limit))) {
            return text.substring(0, limit - 1);
        }
        return text.substring(0, limit);
    }
}
