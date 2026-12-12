package me.iynotuo.judge.core.engine;

import me.iynotuo.judge.core.JudgeOutcome;

/**
 * Receives each completed test case as the engine produces it.
 */
@FunctionalInterface
public interface JudgeProgressListener {

    JudgeProgressListener NOOP = result -> {
    };

    void onCaseCompleted(JudgeOutcome.CaseResult result);
}
