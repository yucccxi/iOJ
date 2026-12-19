package me.iynotuo.judge.core.engine;

import me.iynotuo.judge.core.JudgeContext;
import me.iynotuo.judge.core.JudgeOutcome;
import me.iynotuo.judge.core.JudgeTestcase;
import me.iynotuo.judge.core.LanguageCommands;
import me.iynotuo.judge.core.answer.AnswerChecker;
import me.iynotuo.judge.core.answer.AnswerCheckerFactory;
import me.iynotuo.judge.core.answer.ProgramMessages;
import me.iynotuo.judge.core.config.JudgeProperties;
import me.iynotuo.judge.core.sandbox.Commands;
import me.iynotuo.judge.core.sandbox.InteractiveCommand;
import me.iynotuo.judge.core.sandbox.InteractiveResult;
import me.iynotuo.judge.core.sandbox.IsolateSandbox;
import me.iynotuo.judge.core.sandbox.Limits;
import me.iynotuo.judge.core.sandbox.Sandbox;
import me.iynotuo.judge.core.sandbox.SandboxCommand;
import me.iynotuo.judge.core.sandbox.SandboxFiles;
import me.iynotuo.judge.core.sandbox.SandboxResult;
import me.iynotuo.judge.protocol.SubmissionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Isolate sandbox judge engine.
 *
 * <p>Owns the judging flow (compile once, run test cases in order, aggregate the results) but delegates
 * all process execution to {@link IsolateSandbox} and all answer comparison to an
 * {@link AnswerChecker}. That keeps this class free of both isolate command details and special judge
 * policy.</p>
 *
 * <p>Interactive problems compile an interactor once and run the contestant and interactor in two
 * isolated boxes per test case; the interactor exit code follows the same 0/1/2 protocol as a checker.</p>
 */
@Component
public class IsolateJudgeEngine implements JudgeEngine {

    private static final Logger log = LoggerFactory.getLogger(IsolateJudgeEngine.class);

    private static final int POST_VERDICT_EXIT_GRACE_MS = 1000;
    private static final int INTERACTOR_GRACE_SECONDS = 3;
    private static final int PROGRAM_COMPILE_PROCESSES = 64;
    private static final int PROGRAM_FSIZE_KB = 16 * 1024;
    private static final int MIN_PROGRAM_TIME_MS = 100;

    private final JudgeProperties properties;
    private final Sandbox sandbox;
    private final AnswerCheckerFactory checkerFactory;

    /**
     * Creates the engine and the sandbox it drives.
     *
     * @param properties     judge configuration; supplies limits, language commands and isolate settings
     * @param checkerFactory decides how answers are compared for each submission
     * @throws IllegalStateException when isolate is not executable and startup verification is enabled
     */
    public IsolateJudgeEngine(JudgeProperties properties, AnswerCheckerFactory checkerFactory) {
        this.properties = properties;
        this.sandbox = new IsolateSandbox(properties);
        this.checkerFactory = checkerFactory;
    }

    @Override
    public JudgeOutcome judge(JudgeContext context, JudgeProgressListener listener) {
        Path work = null;
        try {
            work = Files.createTempDirectory("ioj-isolate-");
            SandboxFiles.setPermissions(work, "rwxrwxrwx");

            AnswerChecker checker = null;
            if (context.isInteractive()) {
                JudgeOutcome preparation = prepareInteractor(context, work);
                if (preparation != null) {
                    return preparation;
                }
            } else {
                checker = checkerFactory.create(context, sandbox);
                JudgeOutcome preparation = checker.prepare(work);
                if (preparation != null) {
                    return preparation;
                }
            }

            Path compileDir = SandboxFiles.createDir(work.resolve("compile"));
            JudgeOutcome compileFailure = compile(context, compileDir);
            if (compileFailure != null) {
                return compileFailure;
            }

            JudgeProperties.Isolate isolate = properties.getIsolate();
            JudgeProperties.LanguageConfig language = context.language();
            int timeLimitMs = LanguageCommands.timeLimitMs(context);
            int memoryLimitMb = context.problem().memoryLimitMb();
            int processes = language.getIsolateProcesses() == null
                    ? 1 : Math.max(1, language.getIsolateProcesses());
            int extraMb = language.getIsolateMemoryExtraMb() == null
                    ? 0 : Math.max(0, language.getIsolateMemoryExtraMb());
            Limits runLimits = new Limits(timeLimitMs,
                    (int) Math.ceil(timeLimitMs / 1000.0) + Math.max(1, isolate.getWallTimeExtraSeconds()),
                    Math.max(16, memoryLimitMb + extraMb) * 1024,
                    Math.max(1024, properties.getMaxOutputBytes() / 1024 + 64));

            List<JudgeOutcome.CaseResult> results = new ArrayList<>();
            int maxTimeMs = 0;
            int maxMemoryKb = 0;
            SubmissionStatus overall = SubmissionStatus.ACCEPTED;

            for (JudgeTestcase testcase : context.testcases()) {
                if (context.isCancelled()) {
                    return JudgeOutcome.systemError("judging cancelled");
                }
                SubmissionStatus status;
                String message;
                int caseTimeMs;
                int caseMemoryKb;

                if (context.isInteractive()) {
                    InteractiveCaseResult interactive = judgeInteractiveCase(context, work, compileDir,
                            testcase, runLimits, memoryLimitMb, timeLimitMs, processes);
                    if (interactive.cancelled()) {
                        return JudgeOutcome.systemError("judging cancelled");
                    }
                    status = interactive.status();
                    message = interactive.message();
                    caseTimeMs = interactive.timeMs();
                    caseMemoryKb = interactive.memoryKb();
                } else {
                    Path runDir = SandboxFiles.createDir(work.resolve("run-" + testcase.ordinal()));
                    boolean skipSource = StringUtils.hasText(language.getCompileCommand())
                            && !language.isCopySourceToRun();
                    SandboxFiles.copyArtifacts(compileDir, runDir, language.getSourceFile(), skipSource);
                    SandboxFiles.writeFile(runDir.resolve("input.txt"), testcase.input(), "rw-rw-rw-");

                    SandboxResult run = sandbox.exec(new SandboxCommand(runDir,
                            Commands.split(LanguageCommands.render(language.getRunCommand(), memoryLimitMb, timeLimitMs)),
                            runDir.resolve("input.txt"), runLimits, processes));

                    status = classifyExecution(run);
                    message = caseMessage(status, run);
                    if (status == SubmissionStatus.ACCEPTED) {
                        AnswerChecker.Verdict verdict = checker.verify(testcase, run.stdout(), work);
                        status = verdict.status();
                        message = verdict.message();
                    }
                    caseTimeMs = run.timeMs();
                    caseMemoryKb = run.memoryKb();
                }

                maxTimeMs = Math.max(maxTimeMs, caseTimeMs);
                maxMemoryKb = Math.max(maxMemoryKb, caseMemoryKb);
                JudgeOutcome.CaseResult caseResult = new JudgeOutcome.CaseResult(
                        testcase.ordinal(), status, caseTimeMs,
                        caseMemoryKb > 0 ? caseMemoryKb : null, message);
                results.add(caseResult);
                notifyProgress(listener, caseResult);
                if (context.isCancelled()) {
                    return JudgeOutcome.systemError("judging cancelled");
                }
                if (status != SubmissionStatus.ACCEPTED) {
                    overall = status;
                    break;
                }
            }

            if (results.isEmpty()) {
                return JudgeOutcome.systemError("problem has no test case");
            }
            String judgeMessage = results.get(results.size() - 1).message();
            return new JudgeOutcome(overall, null, judgeMessage, results, maxTimeMs,
                    maxMemoryKb > 0 ? maxMemoryKb : null);
        } catch (Exception ex) {
            log.error("Isolate judging failed for submission {}", context.submission().id(), ex);
            return JudgeOutcome.systemError("isolate judge error: " + ex.getClass().getSimpleName());
        } finally {
            SandboxFiles.deleteRecursively(work);
        }
    }

    private InteractiveCaseResult judgeInteractiveCase(JudgeContext context,
                                                       Path work,
                                                       Path compileDir,
                                                       JudgeTestcase testcase,
                                                       Limits runLimits,
                                                       int memoryLimitMb,
                                                       int timeLimitMs,
                                                       int processes) throws Exception {
        if (context.isCancelled()) {
            return InteractiveCaseResult.cancelledCase();
        }
        Path caseDir = SandboxFiles.createDir(work.resolve("run-" + testcase.ordinal()));
        Path contestantDir = SandboxFiles.createDir(caseDir.resolve("contestant"));
        Path interactorDir = SandboxFiles.createDir(caseDir.resolve("interactor"));

        JudgeProperties.LanguageConfig language = context.language();
        boolean skipSource = StringUtils.hasText(language.getCompileCommand())
                && !language.isCopySourceToRun();
        SandboxFiles.copyArtifacts(compileDir, contestantDir, language.getSourceFile(), skipSource);
        Path interactorBuildDir = work.resolve("interactor-build");
        SandboxFiles.copyArtifacts(interactorBuildDir, interactorDir,
                properties.getInteractor().getSourceFile(), true);
        SandboxFiles.writeFile(interactorDir.resolve("input.txt"), testcase.input(), "rw-rw-rw-");
        SandboxFiles.writeFile(interactorDir.resolve("answer.txt"), testcase.output(), "rw-rw-rw-");

        JudgeProperties.Interactor interactorConfig = properties.getInteractor();
        int interactorCpuMs = (int) Math.min(Integer.MAX_VALUE,
                Math.max(MIN_PROGRAM_TIME_MS, (long) interactorConfig.getTimeLimitMs()));
        int interactorStandaloneWall = (int) Math.ceil(interactorCpuMs / 1000.0) + INTERACTOR_GRACE_SECONDS;
        int interactorWall = Math.max(interactorStandaloneWall,
                runLimits.wallSeconds() + INTERACTOR_GRACE_SECONDS);
        Limits interactorLimits = new Limits(interactorCpuMs, interactorWall,
                Math.max(16, interactorConfig.getMemoryLimitMb()) * 1024, PROGRAM_FSIZE_KB);

        List<String> contestantArgv = Commands.split(
                LanguageCommands.render(language.getRunCommand(), memoryLimitMb, timeLimitMs));
        InteractiveResult result = sandbox.execInteractive(new InteractiveCommand(
                contestantDir,
                contestantArgv,
                runLimits,
                processes,
                interactorDir,
                List.of("interactor"),
                interactorLimits,
                1,
                properties.getMaxOutputBytes(),
                properties.getMaxOutputBytes(),
                POST_VERDICT_EXIT_GRACE_MS,
                context::isCancelled));
        if (result.cancelled()) {
            return InteractiveCaseResult.cancelledCase();
        }
        CaseVerdict verdict = classifyInteractive(context, result);
        SandboxResult contestant = result.contestantResult();
        int timeMs = contestant == null ? 0 : contestant.timeMs();
        int memoryKb = contestant == null ? 0 : contestant.memoryKb();
        return new InteractiveCaseResult(false, verdict.status(), verdict.message(), timeMs, memoryKb);
    }

    private CaseVerdict classifyInteractive(JudgeContext context, InteractiveResult result) {
        SandboxResult contestant = result.contestantResult();
        SandboxResult interactor = result.interactorResult();
        if (contestant == null || interactor == null) {
            return new CaseVerdict(SubmissionStatus.SYSTEM_ERROR, null);
        }
        // Priority 1: sandbox infrastructure failure (only a natural process result is meaningful).
        if ((result.contestantNaturalExit() && contestant.internalError())
                || (result.interactorNaturalExit() && interactor.internalError())) {
            return new CaseVerdict(SubmissionStatus.SYSTEM_ERROR, null);
        }
        // Priority 2: interactor's own failure.
        JudgeProperties.Interactor config = properties.getInteractor();
        int messageLimit = config.getMessageLimitBytes();
        if (result.interactorOutputLimitExceeded()) {
            return checkerError("the interactor exceeded the output limit");
        }
        if (result.interactorNaturalExit()) {
            if (interactor.outOfMemory()) {
                return checkerError("the interactor exceeded the memory limit");
            }
            if (interactor.timedOut() || !interactor.finished()) {
                return checkerError("the interactor exceeded the time limit");
            }
            if (interactor.signalled()) {
                return checkerError(ProgramMessages.firstMessage(
                        interactor.stderr(), "the interactor crashed", messageLimit));
            }
            int exitCode = interactor.exitCode();
            if (exitCode == 0 || exitCode == 1 || exitCode == 2) {
                String message = ProgramMessages.exitCodeMessage(exitCode, interactor.stdout(), messageLimit);
                if (exitCode == 1 || exitCode == 2) {
                    return new CaseVerdict(SubmissionStatus.WRONG_ANSWER, message);
                }
                SubmissionStatus playerStatus = classifyInteractivePlayer(contestant, result);
                if (playerStatus == SubmissionStatus.ACCEPTED) {
                    return new CaseVerdict(SubmissionStatus.ACCEPTED, message);
                }
                return new CaseVerdict(playerStatus, interactivePlayerMessage(playerStatus, contestant));
            }
            return checkerError(ProgramMessages.firstMessage(
                    interactor.stderr(), "the interactor exited with a non-zero exit code", messageLimit));
        }

        // Priority 3/4: no valid interactor verdict yet; report the contestant's abnormal status.
        if (result.contestantOutputLimitExceeded()) {
            return new CaseVerdict(SubmissionStatus.OUTPUT_LIMIT_EXCEEDED, "Output Limit Exceeded");
        }
        if (result.contestantNaturalExit() || result.contestantTerminatedByAgent()) {
            SubmissionStatus playerStatus = classifyInteractivePlayer(contestant, result);
            if (playerStatus != SubmissionStatus.ACCEPTED) {
                return new CaseVerdict(playerStatus, interactivePlayerMessage(playerStatus, contestant));
            }
        }
        return new CaseVerdict(SubmissionStatus.SYSTEM_ERROR, null);
    }

    private SubmissionStatus classifyInteractivePlayer(SandboxResult run, InteractiveResult result) {
        if (result.contestantOutputLimitExceeded() || run.stdoutTruncated()) {
            return SubmissionStatus.OUTPUT_LIMIT_EXCEEDED;
        }
        // The coordinator terminates the contestant only after an AC interactor's exit grace expires
        // (or on abort paths handled by higher priorities); its kill signal must not become a
        // RUNTIME_ERROR verdict.
        if (result.contestantTerminatedByAgent()) {
            return SubmissionStatus.TIME_LIMIT_EXCEEDED;
        }
        if (!run.finished()) {
            return SubmissionStatus.TIME_LIMIT_EXCEEDED;
        }
        if (run.internalError()) {
            return SubmissionStatus.SYSTEM_ERROR;
        }
        if (run.outOfMemory()) {
            return SubmissionStatus.MEMORY_LIMIT_EXCEEDED;
        }
        if (run.timedOut()) {
            return SubmissionStatus.TIME_LIMIT_EXCEEDED;
        }
        if (run.runtimeError()) {
            return SubmissionStatus.RUNTIME_ERROR;
        }
        if (run.exitCode() != 0) {
            return SubmissionStatus.RUNTIME_ERROR;
        }
        return SubmissionStatus.ACCEPTED;
    }

    private String interactivePlayerMessage(SubmissionStatus status, SandboxResult run) {
        return switch (status) {
            case TIME_LIMIT_EXCEEDED -> "Time Limit Exceeded";
            case MEMORY_LIMIT_EXCEEDED -> "Memory Limit Exceeded";
            case OUTPUT_LIMIT_EXCEEDED -> "Output Limit Exceeded";
            case RUNTIME_ERROR -> run.signal() > 0 ? "Killed by signal" : "Non-zero exit code";
            default -> null;
        };
    }

    private CaseVerdict checkerError(String message) {
        return new CaseVerdict(SubmissionStatus.CHECKER_ERROR, message);
    }

    /**
     * Compiles the interactor once per submission, mirroring the checker provenance rules.
     */
    private JudgeOutcome prepareInteractor(JudgeContext context, Path workDir) throws Exception {
        if (!context.hasInteractor()) {
            return JudgeOutcome.checkerError("the interactive problem has no interactor");
        }
        JudgeProperties.Interactor config = properties.getInteractor();
        Path buildDir = SandboxFiles.createDir(workDir.resolve("interactor-build"));
        SandboxFiles.writeFile(buildDir.resolve(config.getSourceFile()), context.interactorCode(), "rw-r--r--");

        int timeMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1000L, config.getCompileTimeoutMs()));
        Limits limits = new Limits(timeMs, (int) Math.ceil(timeMs / 1000.0) + 3,
                Math.max(16, config.getCompileMemoryMb()) * 1024, PROGRAM_FSIZE_KB);
        SandboxResult result = sandbox.exec(new SandboxCommand(buildDir,
                Commands.split(config.getCompileCommand()), null, limits, PROGRAM_COMPILE_PROCESSES));

        if (!result.finished() || result.internalError()) {
            return JudgeOutcome.checkerError("the sandbox failed while compiling the interactor");
        }
        if (result.timedOut()) {
            return JudgeOutcome.checkerError("the interactor did not compile within the compile time limit");
        }
        if (result.exitCode() != 0) {
            String message = result.stderr().isBlank() ? result.stdout() : result.stderr();
            String truncated = ProgramMessages.truncate(message, properties.getMaxCompileOutputBytes());
            return JudgeOutcome.checkerError(truncated.isBlank()
                    ? "the interactor failed to compile" : truncated);
        }
        if (!Files.isRegularFile(buildDir.resolve("interactor"))) {
            return JudgeOutcome.checkerError(
                    "the interactor compile command did not produce a file named interactor");
        }
        return null;
    }

    private void notifyProgress(JudgeProgressListener listener, JudgeOutcome.CaseResult result) {
        if (listener == null) {
            return;
        }
        try {
            listener.onCaseCompleted(result);
        } catch (RuntimeException ex) {
            log.warn("逐点进度回调失败 ordinal={}: {}", result.ordinal(), ex.getMessage());
        }
    }

    /**
     * Compiles the submission inside the sandbox.
     */
    private JudgeOutcome compile(JudgeContext context, Path dir) throws Exception {
        JudgeProperties.LanguageConfig language = context.language();
        SandboxFiles.writeFile(dir.resolve(language.getSourceFile()), context.submission().code(), "rw-r--r--");
        if (!StringUtils.hasText(language.getCompileCommand())) {
            return null;
        }

        JudgeProperties.Isolate isolate = properties.getIsolate();
        Limits limits = new Limits((int) Math.ceil(isolate.getCompileTimeSeconds() * 1000.0),
                (int) Math.ceil(isolate.getCompileWallTimeSeconds()),
                isolate.getCompileCgMemKb(), isolate.getCompileFsizeKb());
        SandboxResult result = sandbox.exec(new SandboxCommand(dir,
                Commands.split(language.getCompileCommand()), null, limits, isolate.getCompileProcesses()));

        if (!result.finished() || result.internalError()) {
            return JudgeOutcome.systemError("isolate failed while compiling");
        }
        if (result.timedOut()) {
            return JudgeOutcome.compilationError("Compile Time Exceeded");
        }
        if (result.exitCode() != 0) {
            String message = result.stderr().isBlank() ? result.stdout() : result.stderr();
            return JudgeOutcome.compilationError(message);
        }
        return null;
    }

    /**
     * Maps the raw sandbox result of one test case to a submission status, ignoring the expected answer.
     */
    private SubmissionStatus classifyExecution(SandboxResult run) {
        if (!run.finished()) {
            return SubmissionStatus.TIME_LIMIT_EXCEEDED;
        }
        if (run.internalError()) {
            return SubmissionStatus.SYSTEM_ERROR;
        }
        if (run.outOfMemory()) {
            return SubmissionStatus.MEMORY_LIMIT_EXCEEDED;
        }
        if (run.timedOut()) {
            return SubmissionStatus.TIME_LIMIT_EXCEEDED;
        }
        if (run.stdoutTruncated()) {
            return SubmissionStatus.OUTPUT_LIMIT_EXCEEDED;
        }
        if (run.runtimeError()) {
            return SubmissionStatus.RUNTIME_ERROR;
        }
        if (run.exitCode() != 0) {
            return SubmissionStatus.RUNTIME_ERROR;
        }
        return SubmissionStatus.ACCEPTED;
    }

    /**
     * Builds the human readable message stored for a failed case.
     */
    private String caseMessage(SubmissionStatus status, SandboxResult run) {
        return switch (status) {
            case TIME_LIMIT_EXCEEDED -> "Time Limit Exceeded";
            case MEMORY_LIMIT_EXCEEDED -> "Memory Limit Exceeded";
            case OUTPUT_LIMIT_EXCEEDED -> "Output Limit Exceeded";
            case RUNTIME_ERROR -> {
                String message = run.stderr() == null ? "" : run.stderr().trim();
                if (!message.isEmpty()) {
                    yield message;
                }
                yield run.signal() > 0 ? "Killed by signal" : "Non-zero exit code";
            }
            default -> null;
        };
    }

    private record CaseVerdict(SubmissionStatus status, String message) {
    }

    private record InteractiveCaseResult(boolean cancelled, SubmissionStatus status, String message,
                                         int timeMs, int memoryKb) {
        static InteractiveCaseResult cancelledCase() {
            return new InteractiveCaseResult(true, SubmissionStatus.SYSTEM_ERROR, null, 0, 0);
        }
    }
}
