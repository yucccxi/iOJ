package me.iynotuo.judge.core.sandbox;

import me.iynotuo.judge.core.config.JudgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Isolate based sandbox.
 *
 * <p>Every command runs in its own box: the box id is taken from a pool, {@code isolate --init} runs,
 * the command executes with cgroup limits, and {@code isolate --cleanup} releases the box. The working
 * directory of the command is bind-mounted at {@code /box}, so the judge process never needs write
 * access to the isolate box root.</p>
 *
 * <p>Sandbox managed files inside the working directory: {@code stdout.txt} (standard output),
 * {@code stderr.txt} (standard error) and {@code empty.txt} (empty stdin). Callers may safely keep their
 * own {@code input.txt}, {@code output.txt} and {@code answer.txt} next to them.</p>
 */
public class IsolateSandbox implements Sandbox {

    private static final Logger log = LoggerFactory.getLogger(IsolateSandbox.class);

    private static final int ISOLATE_OUTPUT_LIMIT = 64 * 1024;
    private static final String BOX_DIR = "/box";
    private static final String STDOUT_FILE = "stdout.txt";
    private static final String STDERR_FILE = "stderr.txt";
    private static final String EMPTY_FILE = "empty.txt";
    private static final String FROM_CONTESTANT = "from_contestant";
    private static final String TO_CONTESTANT = "to_contestant";
    private static final int BUFFER_SIZE = 8192;
    private static final long LANE_CANCEL_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long LANE_JOIN_MS = 2000;

    private final JudgeProperties properties;
    private final Path binary;
    private final Object poolLock = new Object();
    private final Deque<Integer> freeBoxIds = new ArrayDeque<>();
    private final int boxIdCount;

    /**
     * Creates the sandbox and validates the isolate prerequisites.
     *
     * @param properties judge configuration; {@code properties.getIsolate()} supplies the binary path,
     *                   the box id pool and the setup timeouts. Never {@code null}
     * @throws IllegalStateException when startup verification is enabled and the isolate binary is not
     *                               executable, so a misconfigured deployment fails fast instead of
     *                               failing every submission
     */
    public IsolateSandbox(JudgeProperties properties) {
        this.properties = properties;
        JudgeProperties.Isolate isolate = properties.getIsolate();
        this.binary = Path.of(isolate.getBinary());
        if (isolate.isCheckOnStartup() && !Files.isExecutable(binary)) {
            throw new IllegalStateException("isolate binary is not executable: " + binary
                    + ". Add the service user to the 'isolate' group and log in again: "
                    + "sudo usermod -aG isolate $(whoami)");
        }
        int start = Math.max(0, isolate.getBoxIdStart());
        this.boxIdCount = Math.max(1, isolate.getBoxIdCount());
        for (int i = 0; i < boxIdCount; i++) {
            freeBoxIds.addLast(start + i);
        }
    }

    @Override
    public String name() {
        return "isolate";
    }

    @Override
    public SandboxResult exec(SandboxCommand command) throws Exception {
        int[] acquired;
        try {
            acquired = acquireBoxes(1, () -> false);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for an isolate box", ex);
        }
        int boxId = acquired[0];
        try {
            initBox(boxId);
            return runInBox(boxId, command);
        } finally {
            cleanupBox(boxId);
            releaseBoxes(acquired);
        }
    }

    /**
     * Runs a contestant and an interactor concurrently in two separate boxes.
     *
     * <p>The contestant inherits the host pipes of its isolate process for stdin/stdout (no
     * {@code --stdin}/{@code --stdout} flags); the interactor keeps Isolate file redirection for
     * stdin/stdout/stderr and exchanges data through two host-created FIFOs in its working directory.
     * Two dedicated forwarding lanes use interruptible NIO channels; a blocked FIFO {@code open}
     * during abort is woken with a temporary {@code O_RDWR} peer held until the opener leaves the
     * {@code OPENING} state.</p>
     */
    @Override
    public InteractiveResult execInteractive(InteractiveCommand command) throws Exception {
        int[] boxes = acquireBoxes(2, command.cancelled());
        if (boxes == null) {
            return InteractiveResult.cancelledBeforeStart();
        }
        boolean initializedA = false;
        boolean initializedB = false;

        Path contestantDir = command.contestantDir();
        Path interactorDir = command.interactorDir();
        Path contestantMeta = metaFile(contestantDir);
        Path interactorMeta = metaFile(interactorDir);
        Path fromContestant = interactorDir.resolve(FROM_CONTESTANT);
        Path toContestant = interactorDir.resolve(TO_CONTESTANT);

        Process contestantProcess = null;
        Process interactorProcess = null;
        Lane laneA = null;
        Lane laneB = null;
        List<Thread> drainThreads = new ArrayList<>();
        List<Thread> laneThreads = new ArrayList<>();

        try {
            initBox(boxes[0]);
            initializedA = true;
            initBox(boxes[1]);
            initializedB = true;

            prepareInteractiveFiles(contestantDir, interactorDir, fromContestant, toContestant);

            List<String> contestantProgram = boxArgv(command.contestantArgv(), contestantDir);
            List<String> interactorProgram = boxArgv(command.interactorArgv(), interactorDir);
            List<String> contestantCmd = interactiveContestantCommand(boxes[0], contestantDir, contestantMeta,
                    command.contestantProcesses(), command.contestantLimits(), contestantProgram);
            List<String> interactorCmd = isolateCommand(boxes[1], interactorDir,
                    BOX_DIR + "/" + EMPTY_FILE, BOX_DIR + "/" + STDOUT_FILE, BOX_DIR + "/" + STDERR_FILE,
                    interactorMeta, command.interactorProcesses(), command.interactorLimits(),
                    interactorProgram);

            contestantProcess = new ProcessBuilder(contestantCmd).start();
            interactorProcess = new ProcessBuilder(interactorCmd).start();
            try {
                interactorProcess.getOutputStream().close();
            } catch (IOException ignored) {
                // The interactor stdin is a file inside the box; closing the host pipe is best effort.
            }

            StreamCollector contestantErr = new StreamCollector(
                    contestantProcess.getErrorStream(), properties.getMaxCompileOutputBytes());
            Thread cErrThread = daemon(contestantErr, "isolate-contestant-stderr");
            drainThreads.add(cErrThread);
            Thread iOutThread = daemon(new StreamCollector(
                    interactorProcess.getInputStream(), ISOLATE_OUTPUT_LIMIT), "isolate-interactor-stdout");
            drainThreads.add(iOutThread);
            Thread iErrThread = daemon(new StreamCollector(
                    interactorProcess.getErrorStream(), ISOLATE_OUTPUT_LIMIT), "isolate-interactor-stderr");
            drainThreads.add(iErrThread);

            laneA = new Lane(FROM_CONTESTANT, fromContestant, true,
                    contestantProcess.getInputStream(), null,
                    command.maxContestantOutputBytes(), "fifo-contestant-to-interactor");
            laneB = new Lane(TO_CONTESTANT, toContestant, false,
                    null, contestantProcess.getOutputStream(),
                    command.maxInteractorOutputBytes(), "fifo-interactor-to-contestant");
            laneA.start();
            laneB.start();
            laneThreads.add(laneA.thread);
            laneThreads.add(laneB.thread);

            return coordinate(command, contestantProcess, interactorProcess,
                    contestantDir, interactorDir, contestantMeta, interactorMeta,
                    laneA, laneB, contestantErr);
        } finally {
            if (laneA != null) {
                laneA.requestCancel();
            }
            if (laneB != null) {
                laneB.requestCancel();
            }
            destroyIfAlive(contestantProcess);
            destroyIfAlive(interactorProcess);
            closeQuietly(contestantProcess);
            closeQuietly(interactorProcess);
            joinLane(laneA);
            joinLane(laneB);
            for (Thread thread : drainThreads) {
                joinThread(thread, 1000);
            }
            deleteQuietly(fromContestant);
            deleteQuietly(toContestant);
            if (initializedA) {
                cleanupBox(boxes[0]);
            } else {
                cleanupBoxQuietly(boxes[0]);
            }
            if (initializedB) {
                cleanupBox(boxes[1]);
            } else {
                cleanupBoxQuietly(boxes[1]);
            }
            releaseBoxes(boxes);
        }
    }

    private InteractiveResult coordinate(InteractiveCommand command,
                                         Process contestantProcess,
                                         Process interactorProcess,
                                         Path contestantDir,
                                         Path interactorDir,
                                         Path contestantMeta,
                                         Path interactorMeta,
                                         Lane laneA,
                                         Lane laneB,
                                         StreamCollector contestantErr) {
        boolean contestantDone = false;
        boolean interactorDone = false;
        boolean contestantNatural = false;
        boolean interactorNatural = false;
        boolean contestantTerminated = false;
        boolean interactorTerminated = false;
        boolean contestantHandled = false;
        boolean interactorHandled = false;
        boolean cancelled = false;
        boolean contestantWatchdog = false;
        boolean interactorWatchdog = false;
        SandboxResult contestantResult = null;
        SandboxResult interactorResult = null;

        long graceDeadlineNanos = -1;
        long startNanos = System.nanoTime();
        long outerDeadlineNanos = startNanos + TimeUnit.SECONDS.toNanos(
                Math.max(command.contestantLimits().wallSeconds(), command.interactorLimits().wallSeconds()) + 10L);

        while (true) {
            boolean cancelNow = command.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted();
            if (cancelNow) {
                cancelled = true;
            }

            if (!contestantDone && !contestantProcess.isAlive()) {
                contestantDone = true;
                contestantNatural = !contestantTerminated;
                contestantResult = readResult(contestantDir, contestantMeta, !contestantWatchdog,
                        contestantNatural, laneA.outputLimitExceeded, contestantErr);
            }
            if (!interactorDone && !interactorProcess.isAlive()) {
                interactorDone = true;
                interactorNatural = !interactorTerminated;
                interactorResult = readInteractorResult(interactorDir, interactorMeta,
                        !interactorWatchdog, interactorNatural, laneB.outputLimitExceeded);
            }

            if (cancelled) {
                if (!contestantDone && contestantProcess.isAlive()) {
                    contestantTerminated = true;
                    destroyProcess(contestantProcess);
                }
                if (!interactorDone && interactorProcess.isAlive()) {
                    interactorTerminated = true;
                    destroyProcess(interactorProcess);
                }
            } else {
                if (interactorNatural && !interactorHandled && interactorResult != null) {
                    interactorHandled = true;
                    if (isCleanExitZero(interactorResult)) {
                        if (!contestantDone) {
                            graceDeadlineNanos = System.nanoTime()
                                    + TimeUnit.MILLISECONDS.toNanos(Math.max(0, command.interactorCleanExitGraceMs()));
                        }
                    } else if (!contestantDone && contestantProcess.isAlive()) {
                        contestantTerminated = true;
                        destroyProcess(contestantProcess);
                    }
                }
                if (contestantNatural && !contestantHandled && contestantResult != null) {
                    contestantHandled = true;
                    if (isContestantAbnormal(contestantResult, laneA.outputLimitExceeded)
                            && !interactorDone && interactorProcess.isAlive()) {
                        interactorTerminated = true;
                        destroyProcess(interactorProcess);
                    }
                }

                boolean contestantOutputLimit = laneA.outputLimitExceeded;
                boolean interactorOutputLimit = laneB.outputLimitExceeded;
                if (contestantOutputLimit || interactorOutputLimit) {
                    if (!contestantDone && contestantProcess.isAlive()) {
                        contestantTerminated = true;
                        destroyProcess(contestantProcess);
                    }
                    if (!interactorDone && interactorProcess.isAlive()) {
                        interactorTerminated = true;
                        destroyProcess(interactorProcess);
                    }
                }

                if (graceDeadlineNanos >= 0 && !contestantDone && System.nanoTime() >= graceDeadlineNanos) {
                    if (contestantProcess.isAlive()) {
                        contestantTerminated = true;
                        destroyProcess(contestantProcess);
                    }
                    graceDeadlineNanos = -1;
                }
            }

            if (System.nanoTime() > outerDeadlineNanos) {
                if (!contestantDone && contestantProcess.isAlive()) {
                    contestantWatchdog = true;
                    contestantTerminated = true;
                    destroyProcess(contestantProcess);
                }
                if (!interactorDone && interactorProcess.isAlive()) {
                    interactorWatchdog = true;
                    interactorTerminated = true;
                    destroyProcess(interactorProcess);
                }
            }

            if (contestantDone && interactorDone) {
                break;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        if (contestantResult == null) {
            contestantResult = readResult(contestantDir, contestantMeta, !contestantWatchdog,
                    contestantNatural, laneA.outputLimitExceeded, contestantErr);
        }
        if (interactorResult == null) {
            interactorResult = readInteractorResult(interactorDir, interactorMeta,
                    !interactorWatchdog, interactorNatural, laneB.outputLimitExceeded);
        }
        return new InteractiveResult(
                contestantResult,
                interactorResult,
                cancelled,
                contestantNatural,
                interactorNatural,
                contestantTerminated,
                interactorTerminated,
                laneA.outputLimitExceeded,
                laneB.outputLimitExceeded);
    }

    private SandboxResult readResult(Path dir, Path metaFile, boolean finished,
                                     boolean naturalExit, boolean stdoutTruncated, StreamCollector ignored) {
        IsolateMeta meta = IsolateMeta.parse(metaFile);
        String stderr = SandboxFiles.readText(dir.resolve(STDERR_FILE), properties.getMaxCompileOutputBytes());
        boolean missingMeta = naturalExit && !Files.isRegularFile(metaFile);
        String status = missingMeta ? "XX" : meta.status();
        int exitCode = missingMeta ? -1 : meta.exitCode();
        return new SandboxResult(finished, status, exitCode, meta.signal(),
                meta.timeMs(), meta.memoryKb(), meta.outOfMemory(),
                "", stderr, stdoutTruncated);
    }

    private SandboxResult readInteractorResult(Path dir, Path metaFile, boolean finished,
                                               boolean naturalExit, boolean outputLimitExceeded) {
        IsolateMeta meta = IsolateMeta.parse(metaFile);
        Path stdoutFile = dir.resolve(STDOUT_FILE);
        Path stderrFile = dir.resolve(STDERR_FILE);
        String stdout = SandboxFiles.readText(stdoutFile, properties.getMaxOutputBytes());
        String stderr = SandboxFiles.readText(stderrFile, properties.getMaxCompileOutputBytes());
        boolean truncated = SandboxFiles.size(stdoutFile) >= properties.getMaxOutputBytes();
        boolean missingMeta = naturalExit && !Files.isRegularFile(metaFile);
        String status = missingMeta ? "XX" : meta.status();
        int exitCode = missingMeta ? -1 : meta.exitCode();
        return new SandboxResult(finished, status, exitCode, meta.signal(),
                meta.timeMs(), meta.memoryKb(), meta.outOfMemory(),
                stdout, stderr, truncated || outputLimitExceeded);
    }

    private boolean isCleanExitZero(SandboxResult result) {
        return result.finished()
                && !result.internalError()
                && !result.outOfMemory()
                && !result.timedOut()
                && !result.signalled()
                && !result.runtimeError()
                && result.exitCode() == 0;
    }

    private boolean isContestantAbnormal(SandboxResult result, boolean outputLimitExceeded) {
        return outputLimitExceeded
                || !result.finished()
                || result.internalError()
                || result.outOfMemory()
                || result.timedOut()
                || result.runtimeError()
                || result.exitCode() != 0;
    }

    /**
     * Runs one command inside an already initialized box and reads its output back.
     *
     * @param boxId   id of the initialized box; owned by the caller
     * @param command command to execute
     * @return the raw result, including the captured output files
     * @throws Exception when the isolate process cannot be started
     */
    private SandboxResult runInBox(int boxId, SandboxCommand command) throws Exception {
        Path dir = command.directory();
        Path metaFile = metaFile(dir);
        Path stdoutFile = dir.resolve(STDOUT_FILE);
        Path stderrFile = dir.resolve(STDERR_FILE);
        // Isolate silently drops output when the target file does not exist, so both files must exist first.
        SandboxFiles.writeFile(stdoutFile, "", "rw-rw-rw-");
        SandboxFiles.writeFile(stderrFile, "", "rw-rw-rw-");
        SandboxFiles.writeFile(dir.resolve(EMPTY_FILE), "", "rw-rw-rw-");

        String stdin = command.stdin() == null
                ? BOX_DIR + "/" + EMPTY_FILE
                : toSandboxPath(command.stdin(), dir);
        List<String> argv = boxArgv(command.argv(), dir);

        List<String> isolateCommand = isolateCommand(boxId, dir, stdin,
                BOX_DIR + "/" + STDOUT_FILE, BOX_DIR + "/" + STDERR_FILE, metaFile,
                command.processes(), command.limits(), argv);
        ProcResult process = execProcess(isolateCommand, (command.limits().wallSeconds() + 10L) * 1000L);

        IsolateMeta meta = IsolateMeta.parse(metaFile);
        String stdout = SandboxFiles.readText(stdoutFile, properties.getMaxOutputBytes());
        String stderr = SandboxFiles.readText(stderrFile, properties.getMaxCompileOutputBytes());
        boolean truncated = SandboxFiles.size(stdoutFile) >= properties.getMaxOutputBytes();
        if (!process.finished() && StringUtils.hasText(process.output())) {
            log.debug("isolate watchdog fired for box {}: {}", boxId, process.output());
        }
        return new SandboxResult(process.finished(), meta.status(), meta.exitCode(), meta.signal(),
                meta.timeMs(), meta.memoryKb(), meta.outOfMemory(), stdout, stderr, truncated);
    }

    /**
     * Builds the isolate argv for a normal single-process command with file redirection.
     */
    List<String> isolateCommand(int boxId, Path dir, String stdin, String stdout, String stderr,
                                Path metaFile, int processes, Limits limits, List<String> program) {
        List<String> command = isolatePrefix(boxId, dir, processes, limits);
        command.add("--stdin=" + stdin);
        command.add("--stdout=" + stdout);
        command.add("--stderr=" + stderr);
        command.add("--meta=" + metaFile.toAbsolutePath());
        command.add("--run");
        command.add("--");
        command.addAll(program);
        return command;
    }

    /**
     * Builds the isolate argv for a contestant whose stdin/stdout are inherited host pipes.
     * Only stderr is redirected to a file; there is deliberately no {@code --stdin}/{@code --stdout}.
     */
    private List<String> interactiveContestantCommand(int boxId, Path dir, Path metaFile,
                                                      int processes, Limits limits, List<String> argv) {
        List<String> command = isolatePrefix(boxId, dir, processes, limits);
        command.add("--stderr=" + BOX_DIR + "/" + STDERR_FILE);
        command.add("--meta=" + metaFile.toAbsolutePath());
        command.add("--run");
        command.add("--");
        command.addAll(argv);
        return command;
    }

    private List<String> isolatePrefix(int boxId, Path dir, int processes, Limits limits) {
        List<String> command = new ArrayList<>();
        command.add(binary.toString());
        command.add("--cg");
        command.add("--box-id=" + boxId);
        command.add("--processes=" + Math.max(1, processes));
        command.add("--time=" + format(limits.timeMs() / 1000.0));
        command.add("--wall-time=" + format(limits.wallSeconds()));
        command.add("--cg-mem=" + Math.max(1024, limits.cgMemKb()));
        command.add("--fsize=" + Math.max(64, limits.fsizeKb()));
        command.add("--env=PATH=/usr/bin:/bin");
        command.add("--env=TMPDIR=" + BOX_DIR);
        command.add("--env=LANG=C.UTF-8");
        command.add("--dir=" + BOX_DIR + "=" + dir.toAbsolutePath() + ":rw");
        for (String extraDir : properties.getIsolate().getExtraDirs()) {
            if (StringUtils.hasText(extraDir)) {
                command.add("--dir=" + extraDir + "=" + extraDir);
            }
        }
        command.add("--chdir=" + BOX_DIR);
        return command;
    }

    private static Path metaFile(Path dir) {
        return dir.getParent().resolve(dir.getFileName() + ".meta");
    }

    private void prepareInteractiveFiles(Path contestantDir, Path interactorDir,
                                         Path fromContestant, Path toContestant) throws IOException {
        SandboxFiles.writeFile(contestantDir.resolve(STDERR_FILE), "", "rw-rw-rw-");
        SandboxFiles.writeFile(interactorDir.resolve(STDOUT_FILE), "", "rw-rw-rw-");
        SandboxFiles.writeFile(interactorDir.resolve(STDERR_FILE), "", "rw-rw-rw-");
        SandboxFiles.writeFile(interactorDir.resolve(EMPTY_FILE), "", "rw-rw-rw-");
        createFifo(fromContestant);
        createFifo(toContestant);
    }

    private void createFifo(Path path) throws IOException {
        Files.deleteIfExists(path);
        Process process = new ProcessBuilder("mkfifo", path.toString()).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("mkfifo timed out for " + path);
            }
            if (process.exitValue() != 0) {
                String output = new String(process.getInputStream().readAllBytes());
                throw new IOException("mkfifo failed for " + path + ": " + output.trim());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("interrupted while creating FIFO " + path, ex);
        }
        SandboxFiles.setPermissions(path, "rw-rw-rw-");
    }

    private int[] acquireBoxes(int count, BooleanSupplier cancelled) throws InterruptedException {
        synchronized (poolLock) {
            while (freeBoxIds.size() < count) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    return null;
                }
                poolLock.wait(50);
            }
            int[] ids = new int[count];
            for (int i = 0; i < count; i++) {
                ids[i] = freeBoxIds.removeFirst();
            }
            return ids;
        }
    }

    private void releaseBoxes(int[] ids) {
        synchronized (poolLock) {
            for (int id : ids) {
                freeBoxIds.addLast(id);
            }
            poolLock.notifyAll();
        }
    }

    /**
     * Initializes (and implicitly cleans) the given box before a run.
     */
    private void initBox(int boxId) throws IOException, InterruptedException {
        JudgeProperties.Isolate isolate = properties.getIsolate();
        ProcResult result = execProcess(List.of(binary.toString(), "--cg", "--box-id=" + boxId, "--init"),
                isolate.getSetupTimeoutMs());
        String boxRoot = result.stdout().trim();
        if (!result.finished() || result.exitCode() != 0 || boxRoot.isEmpty()
                || !Files.isDirectory(Path.of(boxRoot))) {
            throw new IllegalStateException("isolate --init failed for box " + boxId + ": " + result.output());
        }
    }

    private void cleanupBox(int boxId) {
        try {
            ProcResult result = execProcess(
                    List.of(binary.toString(), "--cg", "--box-id=" + boxId, "--cleanup"),
                    properties.getIsolate().getSetupTimeoutMs());
            if (!result.finished() || result.exitCode() != 0) {
                log.warn("isolate --cleanup failed for box {}: {}", boxId, result.output());
            }
        } catch (Exception ex) {
            log.warn("isolate --cleanup failed for box {}", boxId, ex);
        }
    }

    private void cleanupBoxQuietly(int boxId) {
        try {
            execProcess(List.of(binary.toString(), "--cg", "--box-id=" + boxId, "--cleanup"),
                    properties.getIsolate().getSetupTimeoutMs());
        } catch (Exception ex) {
            log.debug("isolate --cleanup after failed init ignored for box {}: {}", boxId, ex.toString());
        }
    }

    private void destroyIfAlive(Process process) {
        if (process != null && process.isAlive()) {
            destroyProcess(process);
        }
    }

    private void destroyProcess(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.destroy();
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(1000, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private void closeQuietly(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.getInputStream().close();
        } catch (IOException ignored) {
        }
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
        }
        try {
            process.getErrorStream().close();
        } catch (IOException ignored) {
        }
    }

    private void joinLane(Lane lane) {
        if (lane != null) {
            joinThread(lane.thread, LANE_JOIN_MS);
            if (lane.thread != null && lane.thread.isAlive()) {
                log.warn("FIFO forwarding thread did not stop: {}", lane.thread.getName());
            }
        }
    }

    private void joinThread(Thread thread, long timeoutMs) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private void closeQuietly(FileChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }

    private void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    private void closeQuietly(OutputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * Runs a host command with a hard timeout and captures its output.
     */
    private ProcResult execProcess(List<String> command, long timeoutMs) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).start();
        process.getOutputStream().close();
        StreamCollector stdout = new StreamCollector(process.getInputStream(), ISOLATE_OUTPUT_LIMIT);
        StreamCollector stderr = new StreamCollector(process.getErrorStream(), ISOLATE_OUTPUT_LIMIT);
        Thread stdoutThread = daemon(stdout, "isolate-stdout");
        Thread stderrThread = daemon(stderr, "isolate-stderr");

        boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        int exitCode = finished ? process.exitValue() : -1;
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        stdoutThread.join(1000);
        stderrThread.join(1000);
        return new ProcResult(exitCode, finished, stdout.text(), stderr.text());
    }

    private Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Translates host argv into sandbox argv.
     */
    List<String> boxArgv(List<String> argv, Path dir) {
        if (argv.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(argv.size());
        for (int i = 0; i < argv.size(); i++) {
            String token = argv.get(i);
            result.add(i == 0 ? toSandboxExecutable(token, dir) : toSandboxArgument(token, dir));
        }
        return result;
    }

    private String toSandboxExecutable(String token, Path dir) {
        if (token.startsWith("./") || token.startsWith("../") || token.startsWith("/")) {
            return toSandboxPath(dir.resolve(token).normalize(), dir);
        }
        Path candidate = dir.resolve(token);
        if (Files.isRegularFile(candidate)) {
            return toSandboxPath(candidate, dir);
        }
        return resolveExecutable(token);
    }

    private String toSandboxArgument(String token, Path dir) {
        if (token.startsWith("./") || token.startsWith("../") || token.startsWith("/")) {
            return toSandboxPath(dir.resolve(token).normalize(), dir);
        }
        return token;
    }

    private String toSandboxPath(Path hostPath, Path dir) {
        Path absolute = hostPath.toAbsolutePath().normalize();
        Path base = dir.toAbsolutePath().normalize();
        if (absolute.startsWith(base)) {
            return BOX_DIR + "/" + base.relativize(absolute).toString().replace(File.separatorChar, '/');
        }
        return absolute.toString();
    }

    private String resolveExecutable(String name) {
        if (!properties.getIsolate().isResolveExecutables()) {
            return name;
        }
        String resolved = findOnPath(name);
        return resolved == null ? name : resolved;
    }

    private String findOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return null;
        }
        for (String entry : path.split(File.pathSeparator)) {
            Path candidate = Path.of(entry, name);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                try {
                    return candidate.toRealPath().toString();
                } catch (IOException ex) {
                    return candidate.toAbsolutePath().toString();
                }
            }
        }
        return null;
    }

    private String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private record ProcResult(int exitCode, boolean finished, String stdout, String stderr) {
        String output() {
            String error = stderr == null ? "" : stderr.trim();
            String out = stdout == null ? "" : stdout.trim();
            if (error.isEmpty()) {
                return out;
            }
            return out.isEmpty() ? error : out + " | " + error;
        }
    }

    /**
     * One FIFO forwarding lane with a cancellation-safe open and interruptible NIO channel.
     */
    private final class Lane {
        private final String name;
        private final Path fifo;
        private final boolean writer;
        private final InputStream source;
        private final OutputStream sink;
        private final int maxBytes;

        private final Object lock = new Object();
        private State state = State.OPENING;
        private boolean cancelRequested;
        private FileChannel channel;
        private Thread thread;
        private volatile boolean outputLimitExceeded;

        private Lane(String name, Path fifo, boolean writer,
                     InputStream source, OutputStream sink, int maxBytes, String threadName) {
            this.name = name;
            this.fifo = fifo;
            this.writer = writer;
            this.source = source;
            this.sink = sink;
            this.maxBytes = Math.max(1, maxBytes);
            this.threadName = threadName;
        }

        private final String threadName;

        private void start() {
            thread = new Thread(this::run, threadName);
            thread.setDaemon(true);
            thread.start();
        }

        private void run() {
            FileChannel opened = null;
            try {
                synchronized (lock) {
                    if (cancelRequested) {
                        markClosedLocked();
                        return;
                    }
                }
                opened = FileChannel.open(fifo,
                        writer ? StandardOpenOption.WRITE : StandardOpenOption.READ);
                synchronized (lock) {
                    channel = opened;
                    if (cancelRequested) {
                        closeQuietly(opened);
                        channel = null;
                        markClosedLocked();
                        return;
                    }
                    state = State.OPENED;
                }
                if (writer) {
                    transferFromContestant(opened);
                } else {
                    transferToContestant(opened);
                }
            } catch (Exception ex) {
                if (!cancelRequested()) {
                    log.debug("FIFO lane {} ended with {}: {}", name, ex.getClass().getSimpleName(), ex.getMessage());
                }
            } finally {
                FileChannel toClose;
                synchronized (lock) {
                    toClose = channel;
                    channel = null;
                    markClosedLocked();
                }
                closeQuietly(toClose);
                if (!writer) {
                    closeQuietly(sink);
                } else {
                    closeQuietly(source);
                }
            }
        }

        private void transferFromContestant(FileChannel channel) throws IOException {
            byte[] buffer = new byte[BUFFER_SIZE];
            long total = 0;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    return;
                }
                if (read == 0) {
                    continue;
                }
                total += read;
                writeFully(channel, buffer, read);
                if (total >= maxBytes) {
                    outputLimitExceeded = true;
                    return;
                }
            }
        }

        private void transferToContestant(FileChannel channel) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
            long total = 0;
            while (true) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    return;
                }
                if (read == 0) {
                    continue;
                }
                total += read;
                byte[] bytes = buffer.array();
                sink.write(bytes, 0, read);
                sink.flush();
                if (total >= maxBytes) {
                    outputLimitExceeded = true;
                    return;
                }
            }
        }

        private void writeFully(FileChannel channel, byte[] bytes, int length) throws IOException {
            ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, length);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }

        private boolean cancelRequested() {
            synchronized (lock) {
                return cancelRequested;
            }
        }

        /**
         * Cancels this lane and, if its thread is still blocked in {@code open()}, supplies a
         * temporary {@code O_RDWR} peer and holds it until the opener leaves {@link State#OPENING}.
         */
        private void requestCancel() {
            boolean opening;
            FileChannel toClose;
            synchronized (lock) {
                cancelRequested = true;
                opening = state == State.OPENING;
                toClose = state == State.OPENED ? channel : null;
            }
            if (opening) {
                try (RandomAccessFile dummy = new RandomAccessFile(fifo.toFile(), "rw")) {
                    long deadline = System.nanoTime() + LANE_CANCEL_WAIT_NANOS;
                    synchronized (lock) {
                        while (state == State.OPENING) {
                            long remaining = deadline - System.nanoTime();
                            if (remaining <= 0) {
                                log.warn("timed out waking FIFO opener {}", name);
                                break;
                            }
                            TimeUnit.NANOSECONDS.timedWait(lock, Math.min(remaining,
                                    TimeUnit.MILLISECONDS.toNanos(50)));
                        }
                    }
                } catch (Exception ex) {
                    log.debug("FIFO wake-up for {} failed: {}", name, ex.toString());
                }
            }
            if (toClose != null) {
                closeQuietly(toClose);
            }
            Thread current = thread;
            if (current != null) {
                current.interrupt();
            }
        }

        private void markClosedLocked() {
            state = State.CLOSED;
            lock.notifyAll();
        }

        private enum State {
            OPENING,
            OPENED,
            CLOSED
        }
    }
}
