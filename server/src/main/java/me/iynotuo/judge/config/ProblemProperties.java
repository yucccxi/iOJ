package me.iynotuo.judge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Problem configuration.
 */
@ConfigurationProperties(prefix = "ioj.problem")
public class ProblemProperties {

    /**
     * Whether submitting a DRAFT for review publishes it immediately (true) or puts it in
     * PENDING_REVIEW until an administrator approves it (false). Applies uniformly to every
     * author, including administrators.
     * Recommended true for a trusted club and false when registration is open to the public.
     */
    private boolean autoPublish = true;

    /**
     * Maximum number of test cases per problem.
     */
    private int maxTestcases = 100;

    /**
     * Maximum size of a single test case input or output, in UTF-8 bytes
     * ({@code ioj.problem.max-testcase-bytes}, overridable with
     * {@code IOJ_PROBLEM_MAX_TESTCASE_BYTES}).
     *
     * <p>This is the single source of truth for the limit: the request DTO has no
     * {@code @Size} annotation, so the configured value is the one that is enforced.</p>
     */
    private int maxTestcaseBytes = 32 * 1024 * 1024;

    /**
     * Maximum size of an uploaded test case ZIP archive, in bytes
     * ({@code ioj.problem.max-testcase-archive-bytes}, overridable with
     * {@code IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES}).
     */
    private long maxTestcaseArchiveBytes = 1024L * 1024 * 1024;

    /**
     * Maximum uncompressed size of {@code testcases.json} inside an uploaded ZIP archive, in bytes
     * ({@code ioj.problem.max-testcase-json-bytes}, overridable with
     * {@code IOJ_PROBLEM_MAX_TESTCASE_JSON_BYTES}).
     */
    private long maxTestcaseJsonBytes = 1024L * 1024 * 1024;

    /**
     * Maximum number of ZIP imports parsed at the same time. Bounds heap usage because each
     * streamed JSON string may still take up to {@link #maxTestcaseBytes} characters in memory.
     */
    private int maxTestcaseImportConcurrency = 2;

    public boolean isAutoPublish() {
        return autoPublish;
    }

    public void setAutoPublish(boolean autoPublish) {
        this.autoPublish = autoPublish;
    }

    public int getMaxTestcases() {
        return maxTestcases;
    }

    public void setMaxTestcases(int maxTestcases) {
        this.maxTestcases = maxTestcases;
    }

    public int getMaxTestcaseBytes() {
        return maxTestcaseBytes;
    }

    public void setMaxTestcaseBytes(int maxTestcaseBytes) {
        this.maxTestcaseBytes = maxTestcaseBytes;
    }

    public long getMaxTestcaseArchiveBytes() {
        return maxTestcaseArchiveBytes;
    }

    public void setMaxTestcaseArchiveBytes(long maxTestcaseArchiveBytes) {
        this.maxTestcaseArchiveBytes = maxTestcaseArchiveBytes;
    }

    public long getMaxTestcaseJsonBytes() {
        return maxTestcaseJsonBytes;
    }

    public void setMaxTestcaseJsonBytes(long maxTestcaseJsonBytes) {
        this.maxTestcaseJsonBytes = maxTestcaseJsonBytes;
    }

    public int getMaxTestcaseImportConcurrency() {
        return maxTestcaseImportConcurrency;
    }

    public void setMaxTestcaseImportConcurrency(int maxTestcaseImportConcurrency) {
        this.maxTestcaseImportConcurrency = maxTestcaseImportConcurrency;
    }
}
