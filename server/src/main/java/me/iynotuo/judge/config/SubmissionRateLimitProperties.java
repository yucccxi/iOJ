package me.iynotuo.judge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Per-user submission rate limit configuration ({@code ioj.submission.rate-limit.*}).
 */
@ConfigurationProperties(prefix = "ioj.submission.rate-limit")
public class SubmissionRateLimitProperties {

    /**
     * Whether the minimum submission interval is enforced. When false all submissions pass
     * without writing any in-memory state.
     */
    private boolean enabled = true;

    /**
     * Minimum interval between two successful submissions from the same non-admin user, in
     * seconds. A non-positive value disables the interval check.
     */
    private int minIntervalSeconds = 5;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMinIntervalSeconds() {
        return minIntervalSeconds;
    }

    public void setMinIntervalSeconds(int minIntervalSeconds) {
        this.minIntervalSeconds = minIntervalSeconds;
    }
}
