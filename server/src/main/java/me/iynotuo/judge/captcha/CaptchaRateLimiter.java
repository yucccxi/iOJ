package me.iynotuo.judge.captcha;

import me.iynotuo.judge.common.concurrent.IntervalRateLimiter;
import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.CaptchaRateLimitProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * Applies the in-memory per-IP minimum interval between CAPTCHA issuances.
 *
 * <p>The key is the normalized client IP shared by every CAPTCHA purpose. A rejected attempt
 * does not update the stored timestamp. The state is local to this JVM and is lost on restart,
 * matching the single-instance deployment assumption of the main server.</p>
 */
@Service
public class CaptchaRateLimiter {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final IntervalRateLimiter<String> limiter = new IntervalRateLimiter<>();
    private final CaptchaRateLimitProperties properties;

    public CaptchaRateLimiter(CaptchaRateLimitProperties properties) {
        this.properties = properties;
    }

    /**
     * Checks the minimum issuance interval for the client IP and records this accepted issuance.
     *
     * <p>Disabled/non-positive configurations return without touching the limiter. Callers invoke
     * this after the CAPTCHA feature check and IP normalization, before inserting the challenge.</p>
     *
     * @param clientIp normalized client IP
     * @throws BusinessException with {@link ErrorCode#TOO_MANY_REQUESTS} when the interval has not
     *                           elapsed yet
     */
    public void checkAndRecord(String clientIp) {
        if (!properties.isEnabled() || properties.getMinIntervalSeconds() <= 0) {
            return;
        }
        long intervalNanos = TimeUnit.SECONDS.toNanos(properties.getMinIntervalSeconds());
        IntervalRateLimiter.Result result = limiter.tryAcquire(clientIp, intervalNanos);
        if (result.allowed()) {
            return;
        }
        long waitSeconds = Math.max(1L,
                (result.retryAfterNanos() + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND);
        throw BusinessException.of(ErrorCode.TOO_MANY_REQUESTS,
                "图形验证码获取过于频繁，请 " + waitSeconds + " 秒后再试");
    }

    /**
     * Drops entries older than the configured interval; they can no longer block any request.
     */
    @Scheduled(fixedDelayString = "${ioj.captcha.rate-limit.cleanup-interval-ms:600000}")
    public void cleanup() {
        if (!properties.isEnabled() || properties.getMinIntervalSeconds() <= 0) {
            return;
        }
        limiter.evictExpired(TimeUnit.SECONDS.toNanos(properties.getMinIntervalSeconds()));
    }
}
