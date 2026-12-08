package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.submission.mapper.ExpiredLeaseRow;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Requeues tasks whose judge agent stopped heartbeating, and fails tasks that exhausted their retry
 * budget. This replaces the old "reset every JUDGING row on startup" behaviour, which would steal
 * tasks from other agents in a distributed deployment.
 *
 * <p>Each row is handled through {@link JudgeTaskRequeuer}, which commits the state change and
 * enqueues the id before that transaction commits. The reaper itself does not run until startup
 * recovery has rebuilt the queue.</p>
 */
@Component
public class JudgeLeaseReaper {

    private static final Logger log = LoggerFactory.getLogger(JudgeLeaseReaper.class);

    private final SubmissionMapper submissionMapper;
    private final JudgeTaskRequeuer requeuer;
    private final PendingSubmissionQueue pendingQueue;

    public JudgeLeaseReaper(SubmissionMapper submissionMapper,
                            JudgeTaskRequeuer requeuer,
                            PendingSubmissionQueue pendingQueue) {
        this.submissionMapper = submissionMapper;
        this.requeuer = requeuer;
        this.pendingQueue = pendingQueue;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.dispatch.reaper-interval-ms:30000}")
    public void reap() {
        if (!pendingQueue.isReady()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        int requeued = 0;
        int failed = 0;
        // Read without locks, then update each row by primary key. A range update on status or
        // lease_expires_at locks secondary indexes before the row, which deadlocks with claims and
        // results that lock the row first and then update the same secondary index.
        for (ExpiredLeaseRow row : submissionMapper.findExpiredLeases(now)) {
            try {
                JudgeTaskRequeuer.Outcome outcome = requeuer.requeueOrFail(
                        row.getId(), row.getAttemptCount(), now);
                switch (outcome) {
                    case REQUEUED -> requeued++;
                    case FAILED -> failed++;
                    case SKIPPED -> {
                        // The row changed between the read and the conditional update.
                    }
                }
            } catch (RuntimeException ex) {
                // One bad row must not stop recovery of the remaining leases; the next scheduled
                // run retries it because the row is still JUDGING and expired.
                log.warn("回收过期租约失败 submissionId={}", row.getId(), ex);
            }
        }
        if (requeued > 0 || failed > 0) {
            log.warn("回收过期判题租约 requeued={} failed={}", requeued, failed);
        }
    }
}
