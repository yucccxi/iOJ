package me.iynotuo.judge.agent;

import jakarta.annotation.PreDestroy;
import me.iynotuo.judge.core.JudgeOutcome;
import me.iynotuo.judge.core.engine.JudgeEngine;
import me.iynotuo.judge.protocol.JudgeCaseProgress;
import me.iynotuo.judge.protocol.JudgeHello;
import me.iynotuo.judge.protocol.JudgeHelloAck;
import me.iynotuo.judge.protocol.JudgePing;
import me.iynotuo.judge.protocol.JudgePong;
import me.iynotuo.judge.protocol.JudgeResult;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTaskCancelled;
import me.iynotuo.judge.protocol.JudgeTaskHeartbeat;
import me.iynotuo.judge.protocol.JudgeTaskRelease;
import me.iynotuo.judge.protocol.JudgeTaskResult;
import me.iynotuo.judge.protocol.JudgeTaskResultAck;
import me.iynotuo.judge.protocol.JudgeWsMessage;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.ProtocolVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Executes tasks pushed over the WebSocket and reports progress and the final result.
 */
@Component
public class AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);
    private static final long RESULT_RETRY_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(2);

    private final AgentProperties properties;
    private final JudgeAgentWebSocketClient client;
    private final AgentTaskMapper taskMapper;
    private final TestcaseCache testcaseCache;
    private final JudgeEngine judgeEngine;
    private final AgentBootstrap bootstrap;

    private final Semaphore slots;
    private final ExecutorService executor;
    private final ScheduledExecutorService heartbeatExecutor;

    // submissionId + ":" + claimToken
    private final ConcurrentHashMap<String, RunningTask> runningTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<JudgeTaskResultAck>> resultAcks =
            new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private volatile List<Language> languages = List.of();
    private volatile String configVersion = "";
    private volatile long taskHeartbeatIntervalMs;
    private Thread eventThread;

    public AgentRunner(AgentProperties properties,
                       JudgeAgentWebSocketClient client,
                       AgentTaskMapper taskMapper,
                       TestcaseCache testcaseCache,
                       JudgeEngine judgeEngine,
                       AgentBootstrap bootstrap) {
        this.properties = properties;
        this.client = client;
        this.taskMapper = taskMapper;
        this.testcaseCache = testcaseCache;
        this.judgeEngine = judgeEngine;
        this.bootstrap = bootstrap;
        this.slots = new Semaphore(Math.max(1, properties.getConcurrency()));
        this.executor = Executors.newFixedThreadPool(Math.max(1, properties.getConcurrency()), runnable -> {
            Thread thread = new Thread(runnable, "judge-agent-task");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "judge-agent-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (properties.getKey() == null || properties.getKey().isBlank()) {
            log.error("ioj.agent.key 未配置，请在判题机配置文件中设置主服务器创建的 key");
            System.exit(78);
            return;
        }
        AgentBootstrap.BootstrapResult bootstrapResult;
        try {
            bootstrapResult = bootstrap.bootstrap();
        } catch (AgentStartupException ex) {
            log.error("{}", ex.getMessage());
            System.exit(ex.exitCode());
            return;
        }
        languages = bootstrapResult.config().requiredLanguages();
        configVersion = bootstrapResult.config().configVersion();
        JudgeHello hello = new JudgeHello(
                ProtocolVersion.CURRENT,
                properties.getNodeId(),
                hostname(),
                properties.getVersion(),
                languages,
                Math.max(1, properties.getConcurrency()),
                null);
        client.start(hello);
        eventThread = new Thread(this::eventLoop, "judge-agent-events");
        eventThread.setDaemon(true);
        eventThread.start();
        log.info("判题 Agent 已启动 nodeId={} server={} concurrency={} languages={} configVersion={}",
                properties.getNodeId(), properties.getServerUrl(), properties.getConcurrency(),
                languages, configVersion);
    }

    private void eventLoop() {
        while (running.get()) {
            try {
                JudgeAgentEvent event = client.nextEvent();
                if (event.disconnected()) {
                    if (client.isFatal()) {
                        log.error("主服务器拒绝判题机认证，退出");
                        System.exit(78);
                        return;
                    }
                    cancelAllTasks("WebSocket disconnected");
                    continue;
                }
                handle(event.message());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                log.warn("处理主服务器 WebSocket 消息失败: {}", ex.getMessage());
            }
        }
    }

    private void handle(JudgeWsMessage message) {
        if (message == null || message.type() == null) {
            return;
        }
        switch (message.type()) {
            case JudgeWsMessageType.HELLO_ACK -> {
                JudgeHelloAck ack = convert(message, JudgeHelloAck.class);
                if (ack != null) {
                    taskHeartbeatIntervalMs = Math.max(0, ack.taskHeartbeatIntervalMs());
                    log.info("主服务器确认节点 nodeId={} initialLeaseMs={} heartbeatIntervalMs={} "
                                    + "pingIntervalMs={}",
                            ack.nodeId(), ack.initialLeaseMs(), ack.taskHeartbeatIntervalMs(),
                            ack.pingIntervalMs());
                }
            }
            case JudgeWsMessageType.TASK -> acceptTask(convert(message, JudgeTask.class));
            case JudgeWsMessageType.TASK_CANCELLED -> {
                JudgeTaskCancelled cancelled = convert(message, JudgeTaskCancelled.class);
                if (cancelled != null && cancelled.submissionId() != null) {
                    cancelTask(cancelled.submissionId(), cancelled.claimToken(), cancelled.reason());
                }
            }
            case JudgeWsMessageType.TASK_RESULT_ACK -> {
                JudgeTaskResultAck ack = convert(message, JudgeTaskResultAck.class);
                if (ack != null) {
                    CompletableFuture<JudgeTaskResultAck> future =
                            resultAcks.remove(ackKey(ack.submissionId(), ack.claimToken()));
                    if (future != null) {
                        future.complete(ack);
                    }
                }
            }
            case JudgeWsMessageType.PING -> {
                JudgePing ping = convert(message, JudgePing.class);
                if (ping != null) {
                    client.send(JudgeWsMessageType.PONG, new JudgePong(ping.nonce()));
                }
            }
            case JudgeWsMessageType.ERROR -> log.warn("主服务器返回 WebSocket 错误: {}",
                    message.payload());
            default -> log.debug("忽略未知 WebSocket 消息 type={}", message.type());
        }
    }

    private void acceptTask(JudgeTask task) {
        if (task == null || task.taskId() == null
                || task.claimToken() == null || task.claimToken().isBlank()) {
            return;
        }
        if (!slots.tryAcquire()) {
            release(task, "no free slot");
            return;
        }
        RunningTask runningTask = new RunningTask(task);
        RunningTask existing = runningTasks.putIfAbsent(task.claimToken(), runningTask);
        if (existing != null) {
            slots.release();
            release(task, "duplicate claim");
            return;
        }
        startHeartbeat(runningTask);
        try {
            executor.execute(() -> execute(runningTask));
        } catch (RuntimeException ex) {
            runningTasks.remove(task.claimToken(), runningTask);
            stopHeartbeat(runningTask);
            slots.release();
            release(task, "agent shutting down");
            log.warn("提交判题任务到线程池失败 submissionId={}: {}", task.taskId(), ex.getMessage());
        }
    }

    private void execute(RunningTask runningTask) {
        JudgeTask task = runningTask.task;
        try {
            if (runningTask.isCancelled()) {
                return;
            }
            List<AgentTestcase> testcases = testcaseCache.loadOrFetch(task, runningTask::isCancelled);
            if (runningTask.isCancelled()) {
                return;
            }
            JudgeOutcome outcome = judgeEngine.judge(
                    taskMapper.toContext(task, testcases, runningTask::isCancelled),
                    result -> reportProgress(runningTask, result));
            if (runningTask.isCancelled()) {
                return;
            }
            reportResultWithRetry(runningTask, taskMapper.toResult(task, outcome));
        } catch (TaskCancelledException ex) {
            log.info("任务已取消，停止下载/判题 submissionId={} claimToken={}",
                    task.taskId(), task.claimToken());
        } catch (TestcaseChangedException ex) {
            log.warn("测试用例已更新，释放任务 submissionId={}: {}", task.taskId(), ex.getMessage());
            release(task, "testcase changed");
        } catch (Exception ex) {
            log.error("判题执行失败 submissionId={}", task.taskId(), ex);
            if (!runningTask.isCancelled()) {
                reportResultWithRetry(runningTask, taskMapper.systemError(task,
                        "判题机执行失败: " + ex.getMessage()));
            }
        } finally {
            runningTasks.remove(task.claimToken(), runningTask);
            stopHeartbeat(runningTask);
            slots.release();
        }
    }

    private void reportProgress(RunningTask runningTask, JudgeOutcome.CaseResult result) {
        if (runningTask.isCancelled()) {
            return;
        }
        JudgeCaseProgress progress = taskMapper.toCaseProgress(runningTask.task, result);
        if (client.send(JudgeWsMessageType.CASE_PROGRESS, progress)
                && runningTask.firstProgressSent.compareAndSet(false, true)) {
            stopHeartbeat(runningTask);
        }
    }

    private void reportResultWithRetry(RunningTask runningTask, JudgeResult result) {
        JudgeTask task = runningTask.task;
        long deadline = System.nanoTime() + RESULT_RETRY_WINDOW_NANOS;
        JudgeTaskResult payload = new JudgeTaskResult(
                task.submissionId(), result.claimToken(), result.status(), result.timeUsedMs(),
                result.memoryUsedKb(), result.compileMessage(), result.judgeMessage(), result.cases());
        while (running.get() && client.isConnected() && System.nanoTime() < deadline
                && !runningTask.isCancelled()) {
            CompletableFuture<JudgeTaskResultAck> future = new CompletableFuture<>();
            String key = ackKey(task.submissionId(), task.claimToken());
            resultAcks.put(key, future);

            // Failed to report results.
            if (!client.send(JudgeWsMessageType.TASK_RESULT, payload)) {
                resultAcks.remove(key);
                return;
            }
            try {

                // Block
                JudgeTaskResultAck ack = future.get(
                        Math.max(1, properties.getResultAckTimeoutSeconds()), TimeUnit.SECONDS);

                // Only when the task was canceled.
                if (ack == null) {
                    return;
                }
                if (ack.success()) {
                    return;
                }
                if (!ack.retryable()) {
                    log.warn("判题结果被拒绝 submissionId={} code={} message={}",
                            task.taskId(), ack.code(), ack.message());
                    return;
                }
                log.warn("判题结果暂时失败，准备重试 submissionId={}: {}", task.taskId(), ack.message());
            } catch (TimeoutException ex) {
                log.warn("等待判题结果确认超时 submissionId={}", task.taskId());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ex) {
                log.warn("等待判题结果确认失败 submissionId={}: {}", task.taskId(), ex.getMessage());
                return;
            } finally {
                resultAcks.remove(key, future);
            }
            pause(1_000);
        }
        if (running.get() && !runningTask.isCancelled()) {
            log.error("判题结果最终未确认 submissionId={}", task.taskId());
        }
    }

    private void startHeartbeat(RunningTask runningTask) {
        long interval = taskHeartbeatIntervalMs;
        if (interval <= 0) {
            return;
        }
        runningTask.heartbeat = heartbeatExecutor.scheduleAtFixedRate(
                () -> sendHeartbeat(runningTask), 0, interval, TimeUnit.MILLISECONDS);
    }

    private void sendHeartbeat(RunningTask runningTask) {
        JudgeTask task = runningTask.task;
        if (!AgentRunner.this.running.get()
                || !client.isConnected()
                || runningTask.isCancelled()
                || runningTasks.get(task.claimToken()) != runningTask) {
            stopHeartbeat(runningTask);
            return;
        }
        client.send(JudgeWsMessageType.TASK_HEARTBEAT,
                new JudgeTaskHeartbeat(task.submissionId(), task.claimToken()));
    }

    private void stopHeartbeat(RunningTask runningTask) {
        ScheduledFuture<?> future = runningTask.heartbeat;
        if (future != null) {
            future.cancel(false);
            runningTask.heartbeat = null;
        }
    }

    private void cancelTask(Long submissionId, String claimToken, String reason) {
        RunningTask runningTask = claimToken == null || claimToken.isBlank()
                ? findBySubmission(submissionId)
                : runningTasks.get(claimToken);
        if (runningTask == null) {
            log.debug("忽略已不存在的任务取消 submissionId={} claimToken={}", submissionId, claimToken);
            return;
        }
        runningTask.cancelled.set(true);
        stopHeartbeat(runningTask);
        CompletableFuture<JudgeTaskResultAck> future = resultAcks.remove(
                ackKey(runningTask.task.submissionId(), runningTask.task.claimToken()));
        if (future != null) {
            future.complete(null);
        }
        log.warn("主服务器取消任务 submissionId={} claimToken={} reason={}",
                submissionId, claimToken, reason);
    }

    private RunningTask findBySubmission(Long submissionId) {
        for (RunningTask runningTask : runningTasks.values()) {
            if (runningTask.task.submissionId().equals(submissionId)) {
                return runningTask;
            }
        }
        return null;
    }

    private void cancelAllTasks(String reason) {
        if (runningTasks.isEmpty()) {
            return;
        }
        log.warn("{}，停止 {} 个本地任务", reason, runningTasks.size());
        for (RunningTask runningTask : runningTasks.values()) {
            runningTask.cancelled.set(true);
            stopHeartbeat(runningTask);
        }
        for (CompletableFuture<JudgeTaskResultAck> future : resultAcks.values()) {
            future.complete(null);
        }
    }

    private void release(JudgeTask task, String reason) {
        if (task == null) {
            return;
        }
        client.send(JudgeWsMessageType.TASK_RELEASE,
                new JudgeTaskRelease(task.submissionId(), task.claimToken(), reason));
    }

    private String ackKey(Long submissionId, String claimToken) {
        return submissionId + ":" + claimToken;
    }

    private <T> T convert(JudgeWsMessage message, Class<T> type) {
        Object payload = message.payload();
        if (payload == null) {
            return null;
        }
        try {
            return client.convert(payload, type);
        } catch (RuntimeException ex) {
            log.warn("转换 WebSocket payload 失败 type={}: {}", type.getSimpleName(), ex.getMessage());
            return null;
        }
    }

    private String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            return "unknown";
        }
    }

    private void pause(long millis) {
        try {
            Thread.sleep(Math.max(1, millis));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        client.stop();
        cancelAllTasks("agent shutdown");
        if (eventThread != null) {
            eventThread.interrupt();
        }
        heartbeatExecutor.shutdownNow();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
        log.info("判题 Agent 已停止 nodeId={}", properties.getNodeId());
    }

    /**
     * One running claim. Cancellation is scoped by claim token so a requeued submission cannot be
     * blocked by the previous claim's cancellation marker.
     */
    private static final class RunningTask {

        private final JudgeTask task;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean firstProgressSent = new AtomicBoolean();
        private volatile ScheduledFuture<?> heartbeat;

        private RunningTask(JudgeTask task) {
            this.task = task;
        }

        private boolean isCancelled() {
            return cancelled.get();
        }
    }
}
