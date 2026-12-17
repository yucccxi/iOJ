package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.submission.event.SubmissionAcceptedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Increases {@code problems.accepted_count} after the result transaction commits.
 *
 * <p>Doing this after commit is the fix for the ABBA deadlock with problem deletion:</p>
 * <ul>
 *   <li>result: lock submission/cases, commit, release;</li>
 *   <li>listener: then lock problem;</li>
 *   <li>delete: lock problem, cascade submissions.</li>
 * </ul>
 *
 * <p>The counter is redundant display data. A failure here must not turn an already-committed
 * result into a 500 response.</p>
 */
@Component
public class SubmissionAcceptedListener {

    private static final Logger log = LoggerFactory.getLogger(SubmissionAcceptedListener.class);

    private final AcceptedCountUpdater updater;

    public SubmissionAcceptedListener(AcceptedCountUpdater updater) {
        this.updater = updater;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccepted(SubmissionAcceptedEvent event) {
        try {
            int updated = updater.increase(event.problemId());
            if (updated == 0) {
                log.debug("题目不存在或未发布，跳过 accepted_count 更新 submissionId={} problemId={}",
                        event.submissionId(), event.problemId());
            }
        } catch (RuntimeException ex) {
            log.warn("更新 accepted_count 失败 submissionId={} problemId={}",
                    event.submissionId(), event.problemId(), ex);
        }
    }
}
