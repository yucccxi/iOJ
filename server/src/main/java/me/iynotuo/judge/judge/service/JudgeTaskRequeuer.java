package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Moves a claim back to PENDING after lease expiry or disconnect, or fails it once the retry budget
 * is exhausted.
 *
 * <p>Each row is handled in its own transaction. The pending event is published inside that
 * transaction so the queue is updated before commit; a rollback can only leave a stale id, which
 * the CAS claim discards.</p>
 */
@Service
public class JudgeTaskRequeuer {

    private static final String EXHAUSTED_MESSAGE = "判题机多次领取任务后未回报结果，任务已终止";

    private final SubmissionMapper submissionMapper;
    private final ServerJudgeProperties judgeProperties;
    private final ApplicationEventPublisher eventPublisher;

    public JudgeTaskRequeuer(SubmissionMapper submissionMapper,
                             ServerJudgeProperties judgeProperties,
                             ApplicationEventPublisher eventPublisher) {
        this.submissionMapper = submissionMapper;
        this.judgeProperties = judgeProperties;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Requeues one expired claim, or marks it SYSTEM_ERROR when it has no attempts left.
     *
     * @param id           submission id
     * @param claimToken   fencing token of the claim being expired
     * @param attemptCount value read together with the claim
     * @param now          server time used by the conditional update
     * @return what happened, for reaper logging
     */
    @Transactional
    public Outcome requeueOrFail(Long id, String claimToken, Integer attemptCount, LocalDateTime now) {
        int attempts = attemptCount == null ? 0 : attemptCount;
        int maxAttempts = Math.max(1, judgeProperties.getDispatch().getMaxAttempts());

        if (attempts < maxAttempts) {
            int updated = submissionMapper.requeueClaim(id, claimToken, maxAttempts);
            if (updated == 0) {
                return Outcome.SKIPPED;
            }
            eventPublisher.publishEvent(new SubmissionPendingEvent(id));
            return Outcome.REQUEUED;
        }

        int updated = submissionMapper.failClaimAsExpired(id, claimToken, now, maxAttempts,
                EXHAUSTED_MESSAGE);
        return updated == 0 ? Outcome.SKIPPED : Outcome.FAILED;
    }

    /**
     * Fails a PENDING row that somehow exceeded the retry budget. Startup recovery treats this as
     * corrupt state instead of allowing an unbounded number of claims.
     *
     * @return whether the row was changed
     */
    @Transactional
    public boolean failPendingOverAttempts(Long id, LocalDateTime now) {
        int maxAttempts = Math.max(1, judgeProperties.getDispatch().getMaxAttempts());
        return submissionMapper.failPendingOverAttempts(id, now, maxAttempts,
                "任务已超过最大尝试次数，服务器启动时终止") > 0;
    }

    /**
     * Result of one expired-lease handling attempt.
     */
    public enum Outcome {
        REQUEUED,
        FAILED,
        SKIPPED
    }
}
