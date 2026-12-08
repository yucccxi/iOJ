package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.submission.entity.Submission;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Performs the database half of one claim.
 *
 * <p>The in-memory queue decides <em>which</em> id to try; this service decides whether the id can
 * still be claimed. The conditional update is the arbiter, so stale queue entries and concurrent
 * claimers are safe. No range {@code SELECT ... FOR UPDATE} is used, which keeps the claim path
 * free of the REPEATABLE READ gap-lock cycle seen with the old batch scan.</p>
 */
@Service
public class JudgeTaskClaimer {

    private final SubmissionMapper submissionMapper;

    public JudgeTaskClaimer(SubmissionMapper submissionMapper) {
        this.submissionMapper = submissionMapper;
    }

    /**
     * Tries to move one submission from PENDING to JUDGING.
     *
     * @return the claimed submission and its fencing token, or {@code null} when another transaction
     *         already claimed or removed it
     */
    @Transactional
    public ClaimedTask claimOne(Long id, Long keyId, String nodeId, int leaseSeconds) {
        String claimToken = UUID.randomUUID().toString().replace("-", "");
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime leaseExpiresAt = now.plusSeconds(leaseSeconds);

        int updated = submissionMapper.markClaimed(id, keyId, nodeId, claimToken, now, leaseExpiresAt);
        if (updated == 0) {
            return null;
        }

        Submission submission = submissionMapper.findById(id);
        if (submission == null) {
            throw new IllegalStateException("领取后的提交不存在: " + id);
        }
        return new ClaimedTask(submission, claimToken);
    }

    /**
     * A successfully claimed submission and the token needed by later lease operations.
     */
    public record ClaimedTask(Submission submission, String claimToken) {
    }
}
