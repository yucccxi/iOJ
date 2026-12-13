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
import me.iynotuo.judge.protocol.ProtocolVersion;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTaskRelease;
import me.iynotuo.judge.protocol.JudgeTaskResult;
import me.iynotuo.judge.protocol.JudgeTaskResultAck;
import me.iynotuo.judge.protocol.JudgeWsMessage;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import me.iynotuo.judge.protocol.Language;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    private final ConcurrentHashMap<Long, JudgeTask> activeTasks = new ConcurrentHashMap<>();
    private final Set<Long> cancelledTasks = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, CompletableFuture<JudgeTaskResultAck>> resultAcks =
            new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private volatile List<Language> languages = List.of();
    private volatile String configVersion = "";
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
                    log.info("主服务器确认节点 nodeId={} initialLeaseMs={} pingIntervalMs={}",
                            ack.nodeId(), ack.initialLeaseMs(), ack.pingIntervalMs());
                }
            }
            case JudgeWsMessageType.TASK -> acceptTask(convert(message, JudgeTask.class));
            case JudgeWsMessageType.TASK_CANCELLED -> {
                var cancelled = convert(message, me.iynotuo.judge.protocol.JudgeTaskCancelled.class);
                if (cancelled != null && cancelled.submissionId() != null) {
                    cancelledTasks.add(cancelled.submissionId());
                    log.warn("主服务器取消任务 submissionId={} reason={}",
                            cancelled.submissionId(), cancelled.reason());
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
        if (task == null || task.taskId() == null) {
            return;
        }
        if (cancelledTasks.contains(task.taskId())) {
            client.send(JudgeWsMessageType.TASK_RELEASE,
                    new JudgeTaskRelease(
                            task.submissionId(), task.claimToken(), "cancelled before start"));
            return;
        }
        if (!slots.tryAcquire()) {
            client.send(JudgeWsMessageType.TASK_RELEASE,
                    new JudgeTaskRelease(
                            task.submissionId(), task.claimToken(), "no free slot"));
            return;
        }
        activeTasks.put(task.taskId(), task);
        executor.execute(() -> execute(task));
    }

    private void execute(JudgeTask task) {
        try {
            if (cancelledTasks.remove(task.taskId())) {
                return;
            }
            List<AgentTestcase> testcases = testcaseCache.loadOrFetch(task);
            JudgeOutcome outcome = judgeEngine.judge(
                    taskMapper.toContext(task, testcases, () -> cancelledTasks.contains(task.taskId())),
                    result -> reportProgress(task, result));
            if (cancelledTasks.remove(task.taskId())) {
                return;
            }
            reportResultWithRetry(task, taskMapper.toResult(task, outcome));
        } catch (TestcaseChangedException ex) {
            log.warn("测试用例已更新，释放任务 submissionId={}: {}", task.taskId(), ex.getMessage());
            client.send(JudgeWsMessageType.TASK_RELEASE,
                    new JudgeTaskRelease(
                            task.submissionId(), task.claimToken(), "testcase changed"));
        } catch (Exception ex) {
            log.error("判题执行失败 submissionId={}", task.taskId(), ex);
            if (!cancelledTasks.contains(task.taskId())) {
                reportResultWithRetry(task, taskMapper.systemError(task,
                        "判题机执行失败: " + ex.getMessage()));
            }
        } finally {
            activeTasks.remove(task.taskId());
            cancelledTasks.remove(task.taskId());
            slots.release();
        }
    }

    private void reportProgress(JudgeTask task, JudgeOutcome.CaseResult result) {
        if (cancelledTasks.contains(task.taskId())) {
            return;
        }
        JudgeCaseProgress progress = taskMapper.toCaseProgress(task, result);
        client.send(JudgeWsMessageType.CASE_PROGRESS, progress);
    }

    private void reportResultWithRetry(JudgeTask task, JudgeResult result) {
        long deadline = System.nanoTime() + RESULT_RETRY_WINDOW_NANOS;
        JudgeTaskResult payload = new JudgeTaskResult(
                task.submissionId(), result.claimToken(), result.status(), result.timeUsedMs(),
                result.memoryUsedKb(), result.compileMessage(), result.judgeMessage(), result.cases());
        while (running.get() && client.isConnected() && System.nanoTime() < deadline
                && !cancelledTasks.contains(task.taskId())) {
            CompletableFuture<JudgeTaskResultAck> future = new CompletableFuture<>();
            String key = ackKey(task.submissionId(), result.claimToken());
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
        if (running.get() && !cancelledTasks.contains(task.taskId())) {
            log.error("判题结果最终未确认 submissionId={}", task.taskId());
        }
    }

    private void cancelAllTasks(String reason) {
        if (activeTasks.isEmpty()) {
            return;
        }
        log.warn("{}，停止 {} 个本地任务", reason, activeTasks.size());
        for (Long submissionId : activeTasks.keySet()) {
            cancelledTasks.add(submissionId);
        }
        for (CompletableFuture<JudgeTaskResultAck> future : resultAcks.values()) {
            future.complete(null);
        }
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

}
