package me.iynotuo.judge.judge.ws;

import jakarta.annotation.PreDestroy;
import me.iynotuo.judge.judge.service.JudgeKeyService;
import me.iynotuo.judge.judge.service.JudgeTaskClaimer;
import me.iynotuo.judge.judge.service.JudgeTaskRequeuer;
import me.iynotuo.judge.judge.service.JudgeTaskService;
import me.iynotuo.judge.judge.service.PendingSubmissionQueue;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTaskCancelled;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import me.iynotuo.judge.protocol.SubmissionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pushes pending submissions to connected agents with free capacity.
 */
@Component
public class JudgeTaskDispatcher {

    private static final Logger log = LoggerFactory.getLogger(JudgeTaskDispatcher.class);

    private final PendingSubmissionQueue pendingQueue;
    private final JudgeTaskService judgeTaskService;
    private final JudgeSessionRegistry sessions;
    private final JudgeActiveTaskRegistry activeTasks;
    private final JudgeCompletedProgressCache completed;
    private final JudgeTaskRequeuer requeuer;
    private final JudgeKeyService judgeKeyService;

    private final ExecutorService dispatchExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "judge-dispatcher");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService maintenanceExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "judge-dispatcher-maintenance");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean dispatchScheduled = new AtomicBoolean();
    private final AtomicInteger roundRobin = new AtomicInteger();

    public JudgeTaskDispatcher(PendingSubmissionQueue pendingQueue,
                               JudgeTaskService judgeTaskService,
                               JudgeSessionRegistry sessions,
                               JudgeActiveTaskRegistry activeTasks,
                               JudgeCompletedProgressCache completed,
                               JudgeTaskRequeuer requeuer,
                               JudgeKeyService judgeKeyService) {
        this.pendingQueue = pendingQueue;
        this.judgeTaskService = judgeTaskService;
        this.sessions = sessions;
        this.activeTasks = activeTasks;
        this.completed = completed;
        this.requeuer = requeuer;
        this.judgeKeyService = judgeKeyService;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.dispatch.dispatch-interval-ms:1000}")
    public void tick() {
        wakeUp();
    }

    /**
     * Schedules one dispatch pass. Repeated events are coalesced while a pass is running.
     */
    public void wakeUp() {
        if (!dispatchScheduled.compareAndSet(false, true)) {
            return;
        }
        dispatchExecutor.execute(() -> {
            try {
                dispatch();
            } catch (RuntimeException ex) {
                log.error("判题任务下发异常", ex);
            } finally {
                dispatchScheduled.set(false);
            }
        });
    }

    /**
     * Releases a connection slot after a task result, release or cancellation.
     */
    public void taskFinished(JudgeConnection connection, Long submissionId) {
        connection.release(submissionId);
        wakeUp();
    }

    /**
     * Requeues the tasks owned by a closed connection. When a newer connection for the same node is
     * already active, only the old connection's tasks are removed.
     */
    public void onConnectionClosed(JudgeConnection connection, boolean nodeStillOnline) {
        maintenanceExecutor.execute(() -> {
            LocalDateTime now = LocalDateTime.now();
            List<ActiveJudgeTask> tasks = nodeStillOnline
                    ? activeTasks.removeByConnection(connection)
                    : activeTasks.removeByNode(connection.nodeId());
            for (ActiveJudgeTask task : tasks) {
                requeue(task, "判题机连接断开", now);
            }
            wakeUp();
        });
    }

    /**
     * Requeues or fails one in-memory task. Used by the disconnect path and the lease reaper.
     */
    void requeue(ActiveJudgeTask task, String reason, LocalDateTime now) {
        JudgeTaskRequeuer.Outcome outcome = requeuer.requeueOrFail(
                task.submissionId(), task.claimToken(), task.attemptCount(), now);
        if (outcome == JudgeTaskRequeuer.Outcome.FAILED) {
            ActiveJudgeTask.Snapshot snapshot = task.snapshot();
            completed.put(task.submissionId(), SubmissionStatus.SYSTEM_ERROR,
                    snapshot.cases(), snapshot.timeUsedMs(), snapshot.memoryUsedKb(),
                    task.totalCases());
        }
        if (outcome == JudgeTaskRequeuer.Outcome.REQUEUED) {
            log.info("任务已重新排队 submissionId={} reason={}", task.submissionId(), reason);
        }
    }

    private void dispatch() {
        if (!pendingQueue.isReady()) {
            return;
        }
        while (true) {
            List<JudgeConnection> available = availableConnections();
            if (available.isEmpty()) {
                return;
            }
            Long submissionId = pendingQueue.pollFirst();
            if (submissionId == null) {
                return;
            }
            JudgeConnection connection = available.get(
                    Math.floorMod(roundRobin.getAndIncrement(), available.size()));
            if (!connection.tryAcquire(submissionId)) {
                pendingQueue.add(submissionId);
                return;
            }
            JudgeTaskClaimer.ClaimedTask claimed = judgeTaskService.claimOne(
                    submissionId, connection.keyId(), connection.nodeId());
            if (claimed == null) {
                connection.release(submissionId);
                continue;
            }
            JudgeTask task = judgeTaskService.buildTask(claimed);
            if (task == null) {
                connection.release(submissionId);
                judgeTaskService.failClaim(submissionId, claimed.claimToken(),
                        JudgeTaskService.TASK_UNAVAILABLE_MESSAGE);
                continue;
            }
            try {
                activeTasks.register(task, connection.keyId(), connection.nodeId(),
                        claimed.submission().getAttemptCount() == null
                                ? 0 : claimed.submission().getAttemptCount());
            } catch (RuntimeException ex) {
                connection.release(submissionId);
                judgeTaskService.release(submissionId, claimed.claimToken());
                pendingQueue.add(submissionId);
                log.error("登记内存租约失败 submissionId={}", submissionId, ex);
                continue;
            }
            if (!connection.send(JudgeWsMessageType.TASK, task)) {
                activeTasks.removeIfCurrent(submissionId, task.claimToken());
                connection.release(submissionId);
                judgeTaskService.release(submissionId, claimed.claimToken());
                pendingQueue.add(submissionId);
                return;
            }
            touchKey(connection.keyId());
            log.info("判题任务已下发 submissionId={} nodeId={}",
                    submissionId, connection.nodeId());
        }
    }

    private List<JudgeConnection> availableConnections() {
        List<JudgeConnection> result = new ArrayList<>();
        for (JudgeConnection connection : sessions.connections()) {
            if (connection.inFlight() < connection.maxConcurrency()) {
                result.add(connection);
            }
        }
        return result;
    }

    private void touchKey(Long keyId) {
        try {
            judgeKeyService.touch(keyId);
        } catch (RuntimeException ex) {
            log.warn("更新判题 key 最近使用时间失败 keyId={}", keyId, ex);
        }
    }

    @PreDestroy
    public void shutdown() {
        dispatchExecutor.shutdownNow();
        maintenanceExecutor.shutdownNow();
    }

    /**
     * Cancels one task and removes its in-memory lease. Used by the reaper.
     */
    void cancel(ActiveJudgeTask task, String reason) {
        Optional<JudgeConnection> connection = sessions.findByNodeId(task.nodeId());
        connection.ifPresent(item -> {
            item.send(JudgeWsMessageType.TASK_CANCELLED,
                    new JudgeTaskCancelled(task.submissionId(), task.claimToken(), reason));
            item.release(task.submissionId());
        });
    }
}
