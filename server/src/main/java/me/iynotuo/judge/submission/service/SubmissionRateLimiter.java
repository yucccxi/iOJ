package me.iynotuo.judge.submission.service;

import me.iynotuo.judge.common.concurrent.IntervalRateLimiter;
import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.SubmissionRateLimitProperties;
import me.iynotuo.judge.security.LoginUser;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * Applies the in-memory per-user minimum submission interval.
 *
 * <p>Only non-admin users are checked. A rejected attempt does not update the stored timestamp.
 * The state is local to this JVM and is lost on restart, matching the single-instance deployment
 * assumption of the main server.</p>
 */
@Service
public class SubmissionRateLimiter {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final IntervalRateLimiter<Long> limiter = new IntervalRateLimiter<>();
    private final SubmissionRateLimitProperties properties;

    public SubmissionRateLimiter(SubmissionRateLimitProperties properties) {
        this.properties = properties;
    }

    /**
     * Checks the minimum interval for the current user and records this accepted submission.
     *
     * <p>Admins and disabled/non-positive configurations return without touching the limiter.
     * Callers invoke this only after all submission validation has passed and before writing the
     * submission row.</p>
     *
     * @param current authenticated user submitting code
     * @throws BusinessException with {@link ErrorCode#TOO_MANY_REQUESTS} when the interval has not
     *                           elapsed yet
     */
    public void checkAndRecord(LoginUser current) {
        if (!properties.isEnabled()
                || properties.getMinIntervalSeconds() <= 0
                || current.isAdmin()) {
            return;
        }
        long intervalNanos = TimeUnit.SECONDS.toNanos(properties.getMinIntervalSeconds());
        IntervalRateLimiter.Result result = limiter.tryAcquire(current.id(), intervalNanos);
        if (result.allowed()) {
            return;
        }
        long waitSeconds = Math.max(1L,
                (result.retryAfterNanos() + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND);
        throw BusinessException.of(ErrorCode.TOO_MANY_REQUESTS,
                "提交过于频繁，请 " + waitSeconds + " 秒后再试");
    }

    /**
     * Drops entries older than the configured interval; they can no longer block any request.
     */
    @Scheduled(fixedDelayString = "${ioj.submission.rate-limit.cleanup-interval-ms:600000}")
    public void cleanup() {
        if (!properties.isEnabled() || properties.getMinIntervalSeconds() <= 0) {
            return;
        }
        limiter.evictExpired(TimeUnit.SECONDS.toNanos(properties.getMinIntervalSeconds()));
    }
}
