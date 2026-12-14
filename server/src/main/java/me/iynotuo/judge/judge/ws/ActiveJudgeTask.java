package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.protocol.JudgeCaseProgress;
import me.iynotuo.judge.protocol.JudgeCaseResult;
import me.iynotuo.judge.protocol.SubmissionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One submission currently held by a judge agent.
 *
 * <p>Mutable fields are guarded by the registry or use atomic/concurrent types. The lease
 * deadline uses {@link System#nanoTime()} so wall-clock changes cannot extend or shorten it.</p>
 */
public final class ActiveJudgeTask {

    private final Long submissionId;
    private final String claimToken;
    private final Long keyId;
    private final String nodeId;
    private final int attemptCount;
    private final int totalCases;
    private final int effectiveTimeLimitMs;
    private final long setupDeadlineNanos;
    private final AtomicLong deadlineNanos;
    private final ConcurrentSkipListMap<Integer, JudgeCaseResult> cases = new ConcurrentSkipListMap<>();
    private volatile LocalDateTime updatedAt;

    ActiveJudgeTask(Long submissionId,
                    String claimToken,
                    Long keyId,
                    String nodeId,
                    int attemptCount,
                    int totalCases,
                    int effectiveTimeLimitMs,
                    long setupDeadlineNanos,
                    long deadlineNanos,
                    LocalDateTime updatedAt) {
        this.submissionId = submissionId;
        this.claimToken = claimToken;
        this.keyId = keyId;
        this.nodeId = nodeId;
        this.attemptCount = attemptCount;
        this.totalCases = totalCases;
        this.effectiveTimeLimitMs = effectiveTimeLimitMs;
        this.setupDeadlineNanos = setupDeadlineNanos;
        this.deadlineNanos = new AtomicLong(deadlineNanos);
        this.updatedAt = updatedAt;
    }

    Long submissionId() {
        return submissionId;
    }

    String claimToken() {
        return claimToken;
    }

    Long keyId() {
        return keyId;
    }

    String nodeId() {
        return nodeId;
    }

    int attemptCount() {
        return attemptCount;
    }

    int totalCases() {
        return totalCases;
    }

    int effectiveTimeLimitMs() {
        return effectiveTimeLimitMs;
    }

    long setupDeadlineNanos() {
        return setupDeadlineNanos;
    }

    boolean hasProgress() {
        return !cases.isEmpty();
    }

    long deadlineNanos() {
        return deadlineNanos.get();
    }

    LocalDateTime updatedAt() {
        return updatedAt;
    }

    boolean isExpired(long nowNanos) {
        return deadlineNanos.get() <= nowNanos;
    }

    void extend(long newDeadlineNanos, LocalDateTime now) {
        extendLease(newDeadlineNanos);
        updatedAt = now;
    }

    /**
     * Extends the lease without touching {@link #updatedAt()}; a heartbeat is not case progress.
     */
    void extendLease(long newDeadlineNanos) {
        deadlineNanos.accumulateAndGet(newDeadlineNanos, Math::max);
    }

    void addCase(JudgeCaseProgress progress, LocalDateTime now) {
        cases.put(progress.ordinal(), new JudgeCaseResult(
                progress.ordinal(), progress.status(), progress.timeUsedMs(),
                progress.memoryUsedKb(), progress.message()));
        updatedAt = now;
    }

    List<JudgeCaseResult> cases() {
        return List.copyOf(cases.values());
    }

    Snapshot snapshot() {
        List<JudgeCaseResult> current = cases();
        int maxTimeMs = 0;
        int maxMemoryKb = 0;
        for (JudgeCaseResult item : current) {
            if (item.timeUsedMs() != null) {
                maxTimeMs = Math.max(maxTimeMs, item.timeUsedMs());
            }
            if (item.memoryUsedKb() != null) {
                maxMemoryKb = Math.max(maxMemoryKb, item.memoryUsedKb());
            }
        }
        return new Snapshot(submissionId, SubmissionStatus.JUDGING, totalCases,
                current, maxTimeMs > 0 ? maxTimeMs : null,
                maxMemoryKb > 0 ? maxMemoryKb : null, updatedAt);
    }

    /**
     * Immutable view used by the progress endpoint and reaper.
     */
    public record Snapshot(Long submissionId,
                    SubmissionStatus status,
                    int totalCases,
                    List<JudgeCaseResult> cases,
                    Integer timeUsedMs,
                    Integer memoryUsedKb,
                    LocalDateTime updatedAt) {
    }
}
