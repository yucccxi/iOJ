package me.iynotuo.judge.protocol;

/**
 * Naming contract for one test case ZIP bundle.
 *
 * <p>Both the server and the agent must agree on these suffixes; the random key itself is opaque
 * and is never used as the ordinal.</p>
 */
public final class TestcaseBundleFormat {

    public static final String INPUT_SUFFIX = ".in";

    public static final String OUTPUT_SUFFIX = ".out";

    private TestcaseBundleFormat() {
    }

    public static String inputEntry(String randomKey) {
        return randomKey + INPUT_SUFFIX;
    }

    public static String outputEntry(String randomKey) {
        return randomKey + OUTPUT_SUFFIX;
    }

    public static boolean isInputEntry(String entryName) {
        return entryName != null && entryName.endsWith(INPUT_SUFFIX);
    }

    public static boolean isOutputEntry(String entryName) {
        return entryName != null && entryName.endsWith(OUTPUT_SUFFIX);
    }
}
