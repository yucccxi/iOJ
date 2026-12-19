package me.iynotuo.judge.core.sandbox;

/**
 * Raw outcome of one interactive two-process run.
 *
 * <p>Like {@link SandboxResult}, this carries no judging semantics. The engine decides which status
 * wins, using the natural-exit and termination flags recorded here.</p>
 *
 * @param contestantResult         raw contestant result; {@code null} when cancelled before starting
 * @param interactorResult         raw interactor result; {@code null} when cancelled before starting
 * @param cancelled                {@code true} when the run was cancelled
 * @param contestantNaturalExit    {@code true} when the contestant isolate process ended on its own
 * @param interactorNaturalExit    {@code true} when the interactor isolate process ended on its own
 * @param contestantTerminatedByAgent {@code true} when this sandbox terminated the contestant process
 * @param interactorTerminatedByAgent {@code true} when this sandbox terminated the interactor process
 * @param contestantOutputLimitExceeded {@code true} when contestant stdout reached the configured cap
 * @param interactorOutputLimitExceeded {@code true} when interactor output to contestant reached the cap
 */
public record InteractiveResult(SandboxResult contestantResult,
                                SandboxResult interactorResult,
                                boolean cancelled,
                                boolean contestantNaturalExit,
                                boolean interactorNaturalExit,
                                boolean contestantTerminatedByAgent,
                                boolean interactorTerminatedByAgent,
                                boolean contestantOutputLimitExceeded,
                                boolean interactorOutputLimitExceeded) {

    /**
     * Result used when cancellation happened before the two boxes could be acquired.
     */
    public static InteractiveResult cancelledBeforeStart() {
        return new InteractiveResult(null, null, true, false, false, false, false, false, false);
    }
}
