package me.iynotuo.judge.judge.ws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Expires in-memory leases. Only an actually expired task triggers a database update.
 */
@Component
public class JudgeLeaseReaper {

    private static final Logger log = LoggerFactory.getLogger(JudgeLeaseReaper.class);

    private final JudgeActiveTaskRegistry activeTasks;
    private final JudgeTaskDispatcher dispatcher;

    public JudgeLeaseReaper(JudgeActiveTaskRegistry activeTasks, JudgeTaskDispatcher dispatcher) {
        this.activeTasks = activeTasks;
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.dispatch.lease-scan-interval-ms:1000}")
    public void reap() {
        LocalDateTime now = LocalDateTime.now();
        for (ActiveJudgeTask task : activeTasks.removeExpired()) {
            log.warn("判题任务租约过期 submissionId={} nodeId={}",
                    task.submissionId(), task.nodeId());
            dispatcher.cancel(task, "lease expired");
            dispatcher.requeue(task, "lease expired", now);
        }
    }
}
