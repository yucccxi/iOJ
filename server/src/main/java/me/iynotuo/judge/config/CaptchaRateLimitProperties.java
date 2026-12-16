package me.iynotuo.judge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Per-IP CAPTCHA issuance rate limit configuration ({@code ioj.captcha.rate-limit.*}).
 */
@ConfigurationProperties(prefix = "ioj.captcha.rate-limit")
public class CaptchaRateLimitProperties {

    /**
     * Whether the minimum issuance interval is enforced. When false all requests pass without
     * writing any in-memory state.
     */
    private boolean enabled = true;

    /**
     * Minimum interval between two successful CAPTCHA issuances from the same IP, in seconds. A
     * non-positive value disables the interval check.
     */
    private int minIntervalSeconds = 2;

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
