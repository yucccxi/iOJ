package me.iynotuo.judge.core.answer;

/**
 * Shared formatting rules for custom checker and interactor verdict messages.
 */
public final class ProgramMessages {

    private ProgramMessages() {
    }

    /**
     * Truncates free text so it fits the database column or configured message cap.
     *
     * @param text  text to clamp; {@code null} becomes an empty string
     * @param limit maximum number of characters
     * @return the possibly truncated text, never {@code null}
     */
    public static String truncate(String text, int limit) {
        String value = text == null ? "" : text;
        if (value.length() <= limit) {
            return value;
        }
        int end = Math.max(0, limit);
        if (end > 0 && end < value.length()
                && Character.isHighSurrogate(value.charAt(end - 1))
                && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Picks the first non-blank candidate, trims it and clamps it to the configured cap.
     *
     * @param preferred text produced by the program; {@code null} or blank falls back
     * @param fallback  message used when {@code preferred} is blank; may be {@code null}
     * @param limit     maximum number of characters
     * @return the trimmed, truncated message, or {@code null} when both candidates are blank
     */
    public static String firstMessage(String preferred, String fallback, int limit) {
        String trimmed = preferred == null ? "" : preferred.trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        return truncate(trimmed, limit);
    }

    /**
     * Maps a valid checker/interactor exit code to the verdict message.
     *
     * <p>Exit 0 and 1 use stdout with a {@code null} fallback; exit 2 falls back to
     * {@code Presentation Error} when stdout is blank.</p>
     *
     * @param exitCode 0, 1 or 2
     * @param stdout   captured stdout
     * @param limit    maximum message length
     * @return the normalized message, or {@code null}
     */
    public static String exitCodeMessage(int exitCode, String stdout, int limit) {
        return switch (exitCode) {
            case 0, 1 -> firstMessage(stdout, null, limit);
            case 2 -> firstMessage(stdout, "Presentation Error", limit);
            default -> firstMessage(stdout, null, limit);
        };
    }
}
