package me.iynotuo.judge.submission.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.judge.service.PendingSubmissionQueue;
import me.iynotuo.judge.judge.ws.ActiveJudgeTask;
import me.iynotuo.judge.judge.ws.JudgeActiveTaskRegistry;
import me.iynotuo.judge.judge.ws.JudgeCompletedProgressCache;
import me.iynotuo.judge.protocol.JudgeCaseResult;
import me.iynotuo.judge.protocol.SubmissionStatus;
import me.iynotuo.judge.submission.dto.SubmissionCaseVO;
import me.iynotuo.judge.submission.dto.SubmissionProgressItemVO;
import me.iynotuo.judge.submission.dto.SubmissionProgressVO;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

/**
 * Reads judging progress exclusively from memory.
 *
 * <p>No database access is allowed here: the endpoint is polled frequently by the frontend and
 * must not add load to MySQL. Submissions not present in the active registry, completed cache or
 * pending queue are omitted.</p>
 */
@Service
public class SubmissionProgressService {

    private static final int MAX_IDS = 100;

    private final JudgeActiveTaskRegistry activeTasks;
    private final JudgeCompletedProgressCache completed;
    private final PendingSubmissionQueue pendingQueue;

    public SubmissionProgressService(JudgeActiveTaskRegistry activeTasks,
                                     JudgeCompletedProgressCache completed,
                                     PendingSubmissionQueue pendingQueue) {
        this.activeTasks = activeTasks;
        this.completed = completed;
        this.pendingQueue = pendingQueue;
    }

    public SubmissionProgressVO list(List<Long> requestedIds) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return new SubmissionProgressVO(List.of());
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>(requestedIds);
        ids.remove(null);
        if (ids.size() > MAX_IDS) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "ids 最多允许 " + MAX_IDS + " 个");
        }
        List<SubmissionProgressItemVO> items = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Optional<ActiveJudgeTask.Snapshot> active = activeTasks.snapshot(id);
            if (active.isPresent()) {
                items.add(fromActive(active.get()));
                continue;
            }
            Optional<JudgeCompletedProgressCache.CompletedProgress> finished = completed.find(id);
            if (finished.isPresent()) {
                items.add(fromCompleted(finished.get()));
                continue;
            }
            if (pendingQueue.contains(id)) {
                items.add(new SubmissionProgressItemVO(id, SubmissionStatus.PENDING,
                        0, null, null, null, List.of(), null));
            }
        }
        return new SubmissionProgressVO(items);
    }

    private SubmissionProgressItemVO fromActive(ActiveJudgeTask.Snapshot snapshot) {
        return new SubmissionProgressItemVO(
                snapshot.submissionId(),
                SubmissionStatus.JUDGING,
                snapshot.cases().size(),
                snapshot.totalCases(),
                snapshot.timeUsedMs(),
                snapshot.memoryUsedKb(),
                toCaseVOs(snapshot.cases()),
                snapshot.updatedAt());
    }

    private SubmissionProgressItemVO fromCompleted(JudgeCompletedProgressCache.CompletedProgress progress) {
        return new SubmissionProgressItemVO(
                progress.submissionId(),
                progress.status(),
                progress.cases().size(),
                progress.totalCases(),
                progress.timeUsedMs(),
                progress.memoryUsedKb(),
                toCaseVOs(progress.cases()),
                progress.completedAt());
    }

    private List<SubmissionCaseVO> toCaseVOs(List<JudgeCaseResult> cases) {
        return cases.stream()
                .map(item -> new SubmissionCaseVO(item.ordinal(), item.status(),
                        item.timeUsedMs(), item.memoryUsedKb(), item.message()))
                .toList();
    }
}
