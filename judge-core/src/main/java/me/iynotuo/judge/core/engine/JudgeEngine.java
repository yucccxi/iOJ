package me.iynotuo.judge.core.engine;

import me.iynotuo.judge.core.JudgeContext;
import me.iynotuo.judge.core.JudgeOutcome;

/**
 * Judge engine abstraction.
 *
 * <p>The isolate engine is the only implementation. It requires a working isolate binary and
 * enforces limits through cgroups and namespaces.</p>
 *
 * <p>An engine owns the "compile + execute one submission" concern: it receives everything it needs
 * through {@link JudgeContext}, runs test cases in order, stops at the first failure and aggregates
 * the overall status. Persistence and lease retry/cleanup live in the server and in
 * {@code AgentRunner}.</p>
 */
public interface JudgeEngine {

    /**
     * Compiles and runs one submission, returning the per-test-case results.
     *
     * @param context  the full input of one judging run: the submission (source code and language),
     *                 the problem (time/memory/output limits), the ordered test cases, the resolved
     *                 language configuration and the optional custom checker source; never {@code null}
     * @param listener receives each completed test case as soon as its status is known
     * @return the judging outcome, never {@code null}. {@code cases} holds the test cases that were
     *         actually executed, in test-case order; it may be shorter than the test case list because
     *         judging stops at the first failing case. {@code compileMessage} is non-null only for a
     *         compilation error. For normal outcomes, {@code judgeMessage} is the last executed
     *         case's message (for example {@code congratulations!} or the first token mismatch);
     *         system/checker preparation errors keep their own message. {@code memoryUsedKb} may be
     *         {@code null} when the engine cannot measure memory
     */
    JudgeOutcome judge(JudgeContext context, JudgeProgressListener listener);

    /**
     * Convenience overload for callers that do not need live progress.
     */
    default JudgeOutcome judge(JudgeContext context) {
        return judge(context, JudgeProgressListener.NOOP);
    }
}
