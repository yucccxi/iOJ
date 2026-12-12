package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.protocol.JudgeCaseProgress;
import me.iynotuo.judge.protocol.JudgeTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * In-memory leases and per-case progress for tasks currently held by agents.
 *
 * <p>This registry is the source of truth for lease expiry. It never writes to the database;
 * only the reaper touches the database when a task actually expires.</p>
 */
@Component
public class JudgeActiveTaskRegistry {

    private static final Logger log = LoggerFactory.getLogger(JudgeActiveTaskRegistry.class);

    private final ConcurrentHashMap<Long, ActiveJudgeTask> tasks = new ConcurrentHashMap<>();
    private final ServerJudgeProperties properties;

    public JudgeActiveTaskRegistry(ServerJudgeProperties properties) {
        this.properties = properties;
    }

    /**
     * Registers a task after it was successfully pushed to an agent.
     */
    public void register(JudgeTask task, Long keyId, String nodeId, int attemptCount) {
        int effectiveTimeLimitMs = effectiveTimeLimitMs(task);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(initialLeaseMs());
        ActiveJudgeTask active = new ActiveJudgeTask(
                task.submissionId(),
                task.claimToken(),
                keyId,
                nodeId,
                attemptCount,
                task.testcaseRefs().size(),
                effectiveTimeLimitMs,
                deadline,
                LocalDateTime.now());
        ActiveJudgeTask previous = tasks.putIfAbsent(task.submissionId(), active);
        if (previous != null) {
            throw new IllegalStateException("任务已在内存中: " + task.submissionId());
        }
    }

    /**
     * Checks whether a live claim is still active. Used by the testcase download endpoint.
     */
    public boolean isActive(Long submissionId, Long keyId, String claimToken) {
        ActiveJudgeTask task = tasks.get(submissionId);
        if (task == null || task.isExpired(System.nanoTime())) {
            return false;
        }
        return task.keyId().equals(keyId) && task.claimToken().equals(claimToken);
    }

    /**
     * Applies one case result and extends the lease.
     *
     * @return whether the progress was applied
     */
    public boolean applyProgress(Long submissionId, Long keyId, String nodeId,
                                 JudgeCaseProgress progress) {
        ActiveJudgeTask task = tasks.get(submissionId);
        if (task == null
                || !task.keyId().equals(keyId)
                || !task.nodeId().equals(nodeId)
                || !task.claimToken().equals(progress.claimToken())) {
            return false;
        }
        long nowNanos = System.nanoTime();
        if (task.isExpired(nowNanos)) {
            return false;
        }
        if (!isValidProgress(progress)) {
            log.warn("忽略非法逐点进度 submissionId={} ordinal={}", submissionId, progress.ordinal());
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        task.addCase(progress, now);
        task.extend(nowNanos + progressLeaseNanos(task.effectiveTimeLimitMs()), now);
        return true;
    }

    public Optional<ActiveJudgeTask.Snapshot> snapshot(Long submissionId) {
        ActiveJudgeTask task = tasks.get(submissionId);
        return task == null ? Optional.empty() : Optional.of(task.snapshot());
    }

    public Optional<ActiveJudgeTask> find(Long submissionId) {
        return Optional.ofNullable(tasks.get(submissionId));
    }

    /**
     * Removes one task only if its fencing token still matches.
     */
    public Optional<ActiveJudgeTask> removeIfCurrent(Long submissionId, String claimToken) {
        ActiveJudgeTask task = tasks.get(submissionId);
        if (task == null || !task.claimToken().equals(claimToken)) {
            return Optional.empty();
        }
        return tasks.remove(submissionId, task) ? Optional.of(task) : Optional.empty();
    }

    /**
     * Removes and returns every task assigned to a disconnected node.
     */
    public List<ActiveJudgeTask> removeByNode(String nodeId) {
        List<ActiveJudgeTask> removed = new ArrayList<>();
        for (ActiveJudgeTask task : tasks.values()) {
            if (task.nodeId().equals(nodeId) && tasks.remove(task.submissionId(), task)) {
                removed.add(task);
            }
        }
        return removed;
    }

    /**
     * Removes tasks that were active on one specific connection. Used when a reconnect replaced an
     * older connection for the same node, so tasks of the new connection are not touched.
     */
    public List<ActiveJudgeTask> removeByConnection(JudgeConnection connection) {
        List<ActiveJudgeTask> removed = new ArrayList<>();
        for (Long submissionId : connection.activeSubmissionIds()) {
            ActiveJudgeTask task = tasks.get(submissionId);
            if (task != null
                    && task.nodeId().equals(connection.nodeId())
                    && task.keyId().equals(connection.keyId())
                    && tasks.remove(submissionId, task)) {
                removed.add(task);
            }
        }
        return removed;
    }

    /**
     * Removes and returns every lease whose deadline has passed.
     */
    public List<ActiveJudgeTask> removeExpired() {
        long now = System.nanoTime();
        List<ActiveJudgeTask> expired = new ArrayList<>();
        for (ActiveJudgeTask task : tasks.values()) {
            if (task.isExpired(now) && tasks.remove(task.submissionId(), task)) {
                expired.add(task);
            }
        }
        return expired;
    }

    private boolean isValidProgress(JudgeCaseProgress progress) {
        return progress != null
                && progress.ordinal() > 0
                && progress.status() != null
                && progress.status().isFinished()
                && (progress.timeUsedMs() == null || progress.timeUsedMs() >= 0)
                && (progress.memoryUsedKb() == null || progress.memoryUsedKb() >= 0);
    }

    private int effectiveTimeLimitMs(JudgeTask task) {
        double multiplier = task.languageConfig() == null
                ? 1.0 : task.languageConfig().timeMultiplier();
        double effective = task.timeLimitMs() * Math.max(0.1, multiplier);
        return Math.max(1, (int) Math.ceil(effective));
    }

    private long initialLeaseMs() {
        return Math.max(1, properties.getDispatch().getInitialLeaseMs());
    }

    private long progressLeaseNanos(int effectiveTimeLimitMs) {
        double leaseMs = properties.getDispatch().getProgressLeaseMultiplier()
                * effectiveTimeLimitMs
                + properties.getDispatch().getProgressLeaseExtraMs();
        return TimeUnit.MILLISECONDS.toNanos(Math.max(1, (long) Math.ceil(leaseMs)));
    }
}
