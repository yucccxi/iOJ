package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.submission.mapper.PendingSubmissionRow;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Periodic safety net for the in-memory pending queue.
 *
 * <p>It only reads PENDING ids and is deliberately infrequent. The normal path is the AFTER_COMMIT
 * event from submission/release/requeue; this scan covers a process failure between commit and
 * enqueue without forcing a server restart.</p>
 */
@Component
public class PendingSubmissionReconciliation {

    private static final Logger log = LoggerFactory.getLogger(PendingSubmissionReconciliation.class);

    private final SubmissionMapper submissionMapper;
    private final PendingSubmissionQueue queue;
    private final ServerJudgeProperties properties;

    public PendingSubmissionReconciliation(SubmissionMapper submissionMapper,
                                           PendingSubmissionQueue queue,
                                           ServerJudgeProperties properties) {
        this.submissionMapper = submissionMapper;
        this.queue = queue;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.dispatch.reconcile-interval-ms:30000}")
    public void reconcile() {
        if (!queue.isReady()) {
            return;
        }
        int batchSize = Math.max(1, properties.getDispatch().getRecoveryBatchSize());
        int added = 0;
        long afterId = 0L;
        while (true) {
            List<PendingSubmissionRow> pending = submissionMapper.findPendingIds(afterId, batchSize);
            if (pending.isEmpty()) {
                break;
            }
            for (PendingSubmissionRow row : pending) {
                if (queue.add(row.getId())) {
                    added++;
                }
                afterId = row.getId();
            }
        }
        if (added > 0) {
            log.info("待判题队列对账完成 added={}", added);
        }
    }
}
