package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.protocol.JudgeCaseResult;
import me.iynotuo.judge.protocol.SubmissionStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Short-lived memory cache of finished submissions.
 *
 * <p>The progress endpoint must not query the database. Final results are therefore copied here
 * after the result transaction commits and removed by {@link JudgeProgressCleanup} once their
 * retention period expires.</p>
 */
@Component
public class JudgeCompletedProgressCache {

    private final ConcurrentHashMap<Long, CompletedProgress> completed = new ConcurrentHashMap<>();

    public void put(Long submissionId,
                    SubmissionStatus status,
                    List<JudgeCaseResult> cases,
                    Integer timeUsedMs,
                    Integer memoryUsedKb,
                    int totalCases) {
        completed.put(submissionId, new CompletedProgress(
                submissionId, status, List.copyOf(cases), timeUsedMs, memoryUsedKb,
                totalCases, LocalDateTime.now()));
    }

    public Optional<CompletedProgress> find(Long submissionId) {
        return Optional.ofNullable(completed.get(submissionId));
    }

    /**
     * Removes entries completed before {@code cutoff}.
     */
    public int removeCompletedBefore(LocalDateTime cutoff) {
        int removed = 0;
        for (CompletedProgress progress : completed.values()) {
            if (progress.completedAt().isBefore(cutoff)
                    && completed.remove(progress.submissionId(), progress)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Immutable finished-task snapshot used by the progress endpoint.
     */
    public record CompletedProgress(Long submissionId,
                                    SubmissionStatus status,
                                    List<JudgeCaseResult> cases,
                                    Integer timeUsedMs,
                                    Integer memoryUsedKb,
                                    int totalCases,
                                    LocalDateTime completedAt) {
    }
}
