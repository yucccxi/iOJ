package me.iynotuo.judge.core.sandbox;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A two-process interactive run: the contestant and the author supplied interactor execute in two
 * separate Isolate boxes and exchange bytes through two host-created FIFOs in the interactor directory.
 *
 * @param contestantDir            host working directory of the contestant, mounted as {@code /box}
 * @param contestantArgv           contestant command argv (host paths are translated by the sandbox)
 * @param contestantLimits         contestant resource limits
 * @param contestantProcesses      maximum processes/threads in the contestant box
 * @param interactorDir            host working directory of the interactor, mounted as {@code /box}
 * @param interactorArgv           interactor command argv, typically {@code [interactor]}
 * @param interactorLimits         interactor resource limits
 * @param interactorProcesses      maximum processes/threads in the interactor box
 * @param maxContestantOutputBytes maximum bytes forwarded from contestant stdout to the interactor
 * @param maxInteractorOutputBytes maximum bytes forwarded from the interactor to contestant stdin
 * @param interactorCleanExitGraceMs how long to wait for the contestant after a clean (exit 0)
 *                                   natural interactor exit before terminating it; other interactor
 *                                   exits terminate the contestant immediately
 * @param cancelled                cancellation predicate checked while waiting and opening FIFOs
 */
public record InteractiveCommand(Path contestantDir,
                                 List<String> contestantArgv,
                                 Limits contestantLimits,
                                 int contestantProcesses,
                                 Path interactorDir,
                                 List<String> interactorArgv,
                                 Limits interactorLimits,
                                 int interactorProcesses,
                                 int maxContestantOutputBytes,
                                 int maxInteractorOutputBytes,
                                 long interactorCleanExitGraceMs,
                                 BooleanSupplier cancelled) {

    public InteractiveCommand {
        contestantArgv = contestantArgv == null ? List.of() : List.copyOf(contestantArgv);
        interactorArgv = interactorArgv == null ? List.of() : List.copyOf(interactorArgv);
        cancelled = cancelled == null ? () -> false : cancelled;
    }
}
