package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.submission.mapper.JudgingSubmissionRow;
import me.iynotuo.judge.submission.mapper.PendingSubmissionRow;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Rebuilds the in-memory dispatch queue at startup.
 *
 * <p>All JUDGING rows are reset: task leases live in memory and are lost when the server restarts,
 * and every agent WebSocket connection is closed at the same time. Old agents can no longer report
 * a result that matches a fresh claim token.</p>
 *
 * <p>This design assumes a single main server. Running multiple server instances would let two
 * startup recoveries reset each other's in-flight claims; multi-instance deployment needs a leader
 * lock and a shared queue.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
@ConditionalOnProperty(prefix = "ioj.judge.dispatch", name = "startup-recovery-enabled",
        havingValue = "true", matchIfMissing = true)
public class PendingSubmissionRecovery implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PendingSubmissionRecovery.class);

    private final SubmissionMapper submissionMapper;
    private final JudgeTaskRequeuer requeuer;
    private final PendingSubmissionQueue queue;
    private final JudgeNodeService judgeNodeService;
    private final ServerJudgeProperties judgeProperties;

    public PendingSubmissionRecovery(SubmissionMapper submissionMapper,
                                     JudgeTaskRequeuer requeuer,
                                     PendingSubmissionQueue queue,
                                     JudgeNodeService judgeNodeService,
                                     ServerJudgeProperties judgeProperties) {
        this.submissionMapper = submissionMapper;
        this.requeuer = requeuer;
        this.queue = queue;
        this.judgeNodeService = judgeNodeService;
        this.judgeProperties = judgeProperties;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            recover();
        } catch (RuntimeException ex) {
            log.error("待判题队列启动恢复失败，拒绝开始领取任务", ex);
            throw ex;
        }
    }

    /**
     * Rebuilds the queue and marks it ready. Exposed for tests and for an explicit operator rebuild.
     */
    public void recover() {
        judgeNodeService.markAllOffline();
        LocalDateTime now = LocalDateTime.now();
        int maxAttempts = Math.max(1, judgeProperties.getDispatch().getMaxAttempts());
        int batchSize = Math.max(1, judgeProperties.getDispatch().getRecoveryBatchSize());

        int requeued = 0;
        int failed = 0;
        int skipped = 0;
        long afterId = 0L;
        while (true) {
            List<JudgingSubmissionRow> judging = submissionMapper.findJudgingIdsAfter(afterId, batchSize);
            if (judging.isEmpty()) {
                break;
            }
            for (JudgingSubmissionRow row : judging) {
                JudgeTaskRequeuer.Outcome outcome = requeuer.requeueOrFail(
                        row.getId(), row.getClaimToken(), row.getAttemptCount(), now);
                switch (outcome) {
                    case REQUEUED -> requeued++;
                    case FAILED -> failed++;
                    case SKIPPED -> skipped++;
                }
                afterId = row.getId();
            }
        }

        int enqueued = 0;
        int failedPending = 0;
        afterId = 0L;
        while (true) {
            List<PendingSubmissionRow> pending = submissionMapper.findPendingIds(afterId, batchSize);
            if (pending.isEmpty()) {
                break;
            }
            for (PendingSubmissionRow row : pending) {
                int attempts = row.getAttemptCount() == null ? 0 : row.getAttemptCount();
                if (attempts >= maxAttempts) {
                    if (requeuer.failPendingOverAttempts(row.getId(), now)) {
                        failedPending++;
                    }
                } else {
                    queue.add(row.getId());
                    enqueued++;
                }
                afterId = row.getId();
            }
        }

        queue.markReady();
        log.info("待判题队列启动恢复完成 requeued={} failed={} skipped={} enqueued={} failedPending={}",
                requeued, failed, skipped, enqueued, failedPending);
    }
}
