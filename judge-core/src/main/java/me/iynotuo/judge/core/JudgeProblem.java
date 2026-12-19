package me.iynotuo.judge.core;

import me.iynotuo.judge.protocol.ProblemType;

/**
 * The problem limits a judge engine needs, decoupled from the database entity.
 *
 * @param id            problem id, used in logs
 * @param timeLimitMs   base time limit in milliseconds
 * @param memoryLimitMb memory limit in megabytes
 * @param problemType   whether the problem is standard or interactive
 */
public record JudgeProblem(Long id, int timeLimitMs, int memoryLimitMb, ProblemType problemType) {

    public JudgeProblem {
        problemType = problemType == null ? ProblemType.STANDARD : problemType;
    }

    public boolean isInteractive() {
        return problemType == ProblemType.INTERACTIVE;
    }
}
