package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.problem.mapper.ProblemMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Updates the redundant accepted counter outside the result transaction.
 *
 * <p>This exists as a separate bean so the {@code AFTER_COMMIT} listener gets its own transaction.
 * The update is a single primary-key statement; if the problem was deleted concurrently, it affects
 * zero rows and the caller logs that instead of failing the already-committed result.</p>
 */
@Service
public class AcceptedCountUpdater {

    private final ProblemMapper problemMapper;

    public AcceptedCountUpdater(ProblemMapper problemMapper) {
        this.problemMapper = problemMapper;
    }

    /**
     * Runs in a new transaction because an {@code AFTER_COMMIT} listener may still be inside the
     * completed transaction's synchronization lifecycle. {@code REQUIRES_NEW} avoids silently
     * joining a transaction that has already committed.
     *
     * @return number of updated problem rows; zero means the problem no longer exists or is not PUBLISHED
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int increase(Long problemId) {
        return problemMapper.increaseAcceptedCountIfPublished(problemId);
    }
}
