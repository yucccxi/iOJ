package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.judge.entity.JudgeKey;
import me.iynotuo.judge.judge.service.JudgeKeyService;
import me.iynotuo.judge.judge.service.JudgeNodeService;
import me.iynotuo.judge.judge.service.JudgeResultService;
import me.iynotuo.judge.judge.service.JudgeTaskService;
import me.iynotuo.judge.protocol.JudgeCaseProgress;
import me.iynotuo.judge.protocol.JudgeHello;
import me.iynotuo.judge.protocol.JudgeHelloAck;
import me.iynotuo.judge.protocol.JudgePong;
import me.iynotuo.judge.protocol.JudgeResult;
import me.iynotuo.judge.protocol.JudgeTaskCancelled;
import me.iynotuo.judge.protocol.JudgeTaskHeartbeat;
import me.iynotuo.judge.protocol.JudgeTaskRelease;
import me.iynotuo.judge.protocol.JudgeTaskResult;
import me.iynotuo.judge.protocol.JudgeTaskResultAck;
import me.iynotuo.judge.protocol.JudgeWsError;
import me.iynotuo.judge.protocol.JudgeWsMessage;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.ProtocolVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * WebSocket control plane for judge agents.
 */
@Component
public class JudgeWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(JudgeWebSocketHandler.class);
    private static final String CONNECTION_ATTRIBUTE = "judgeConnection";

    private final JsonMapper json;
    private final JudgeSessionRegistry sessions;
    private final JudgeNodeService judgeNodeService;
    private final JudgeKeyService judgeKeyService;
    private final JudgeTaskDispatcher dispatcher;
    private final JudgeActiveTaskRegistry activeTasks;
    private final JudgeCompletedProgressCache completed;
    private final JudgeResultService judgeResultService;
    private final JudgeTaskService judgeTaskService;
    private final ServerJudgeProperties properties;

    public JudgeWebSocketHandler(JsonMapper json,
                                 JudgeSessionRegistry sessions,
                                 JudgeNodeService judgeNodeService,
                                 JudgeKeyService judgeKeyService,
                                 JudgeTaskDispatcher dispatcher,
                                 JudgeActiveTaskRegistry activeTasks,
                                 JudgeCompletedProgressCache completed,
                                 JudgeResultService judgeResultService,
                                 JudgeTaskService judgeTaskService,
                                 ServerJudgeProperties properties) {
        this.json = json;
        this.sessions = sessions;
        this.judgeNodeService = judgeNodeService;
        this.judgeKeyService = judgeKeyService;
        this.dispatcher = dispatcher;
        this.activeTasks = activeTasks;
        this.completed = completed;
        this.judgeResultService = judgeResultService;
        this.judgeTaskService = judgeTaskService;
        this.properties = properties;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(properties.getWs().getMaxMessageBytes());
        Object keyId = session.getAttributes().get(JudgeHandshakeInterceptor.KEY_ID_ATTRIBUTE);
        if (!(keyId instanceof Long)) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION.withReason("missing judge principal"));
            return;
        }
        sessions.trackPending(session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        JudgeWsMessage envelope;
        try {
            envelope = json.readValue(message.getPayload(), JudgeWsMessage.class);
        } catch (RuntimeException ex) {
            sendErrorAndClose(session, "非法 WebSocket 消息");
            return;
        }
        if (envelope == null || envelope.type() == null) {
            sendErrorAndClose(session, "WebSocket 消息缺少 type");
            return;
        }
        if (JudgeWsMessageType.HELLO.equals(envelope.type())) {
            handleHello(session, envelope);
            return;
        }
        Object attribute = session.getAttributes().get(CONNECTION_ATTRIBUTE);
        if (!(attribute instanceof JudgeConnection connection)) {
            sendErrorAndClose(session, "必须先发送 hello");
            return;
        }
        connection.touch();
        connection.submit(() -> handleRegistered(connection, envelope));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        session.getAttributes().remove(CONNECTION_ATTRIBUTE);
        sessions.remove(session).ifPresent(connection -> {
            boolean nodeStillOnline = sessions.findByNodeId(connection.nodeId()).isPresent();
            log.info("判题机连接关闭 nodeId={} status={} replaced={}",
                    connection.nodeId(), status, nodeStillOnline);
            if (!nodeStillOnline) {
                judgeNodeService.disconnect(connection.nodeId());
            }
            dispatcher.onConnectionClosed(connection, nodeStillOnline);
        });
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.warn("判题机 WebSocket 传输错误 sessionId={}: {}", session.getId(), exception.getMessage());
        session.close(CloseStatus.SERVER_ERROR);
    }

    private void handleHello(WebSocketSession session, JudgeWsMessage envelope) {
        if (session.getAttributes().containsKey(CONNECTION_ATTRIBUTE)) {
            sendErrorAndClose(session, "重复的 hello");
            return;
        }
        Long keyId = (Long) session.getAttributes().get(JudgeHandshakeInterceptor.KEY_ID_ATTRIBUTE);
        JudgeHello hello = convert(envelope.payload(), JudgeHello.class);
        if (hello == null || hello.protocolVersion() != ProtocolVersion.CURRENT) {
            sendErrorAndClose(session, "协议版本不匹配，请升级判题 Agent");
            return;
        }
        if (hello.nodeId() == null || hello.nodeId().isBlank()) {
            sendErrorAndClose(session, "nodeId 不能为空");
            return;
        }
        List<Language> missing = missingLanguages(hello.languages());
        if (!missing.isEmpty()) {
            sendErrorAndClose(session, "判题机缺少服务器要求的语言: " + String.join(",", missing.stream()
                    .map(Enum::name).toList()));
            return;
        }
        JudgeKey key = judgeKeyService.require(keyId);
        if (key == null || !Boolean.TRUE.equals(key.getEnabled())
                || (key.getExpiresAt() != null && !key.getExpiresAt().isAfter(LocalDateTime.now()))) {
            sendErrorAndClose(session, "判题 key 已失效");
            return;
        }
        Optional<JudgeConnection> existingForKey = sessions.findByKeyId(keyId);
        if (existingForKey.isPresent() && !existingForKey.get().nodeId().equals(hello.nodeId())) {
            sendErrorAndClose(session, "一个判题 key 只能绑定一个 nodeId");
            return;
        }
        try {
            judgeNodeService.connect(hello, keyId);
        } catch (BusinessException ex) {
            sendErrorAndClose(session, ex.getMessage());
            return;
        }
        JudgeConnection connection = sessions.register(session, keyId, hello, key.getExpiresAt());
        session.getAttributes().put(CONNECTION_ATTRIBUTE, connection);
        connection.send(JudgeWsMessageType.HELLO_ACK, new JudgeHelloAck(
                ProtocolVersion.CURRENT,
                hello.nodeId(),
                System.currentTimeMillis(),
                properties.getDispatch().getInitialLeaseMs(),
                properties.getDispatch().getProgressLeaseMultiplier(),
                properties.getDispatch().getProgressLeaseExtraMs(),
                properties.getWs().getPingIntervalMs(),
                properties.getDispatch().getTaskHeartbeatIntervalMs()));
        log.info("判题机连接就绪 nodeId={} keyId={} maxConcurrency={}",
                hello.nodeId(), keyId, hello.maxConcurrency());
        dispatcher.wakeUp();
    }

    private void handleRegistered(JudgeConnection connection, JudgeWsMessage envelope) {
        switch (envelope.type()) {
            case JudgeWsMessageType.CASE_PROGRESS -> handleProgress(connection, envelope);
            case JudgeWsMessageType.TASK_HEARTBEAT -> handleHeartbeat(connection, envelope);
            case JudgeWsMessageType.TASK_RESULT -> handleResult(connection, envelope);
            case JudgeWsMessageType.TASK_RELEASE -> handleRelease(connection, envelope);
            case JudgeWsMessageType.PONG -> {
                JudgePong pong = convert(envelope.payload(), JudgePong.class);
                if (pong == null) {
                    log.debug("忽略缺少 payload 的 pong nodeId={}", connection.nodeId());
                }
            }
            default -> connection.send(JudgeWsMessageType.ERROR,
                    new JudgeWsError(1000, "未知消息类型: " + envelope.type()));
        }
    }

    private void handleProgress(JudgeConnection connection, JudgeWsMessage envelope) {
        JudgeCaseProgress progress = convert(envelope.payload(), JudgeCaseProgress.class);
        if (progress == null || progress.submissionId() == null) {
            log.warn("忽略非法逐点进度 nodeId={}", connection.nodeId());
            return;
        }
        boolean applied = activeTasks.applyProgress(progress.submissionId(), connection.keyId(),
                connection.nodeId(), progress);
        if (!applied) {
            connection.send(JudgeWsMessageType.TASK_CANCELLED,
                    new JudgeTaskCancelled(progress.submissionId(), progress.claimToken(),
                            "progress rejected"));
        }
    }

    private void handleHeartbeat(JudgeConnection connection, JudgeWsMessage envelope) {
        JudgeTaskHeartbeat heartbeat = convert(envelope.payload(), JudgeTaskHeartbeat.class);
        if (heartbeat == null || heartbeat.submissionId() == null
                || heartbeat.claimToken() == null || heartbeat.claimToken().isBlank()) {
            log.warn("忽略非法任务心跳 nodeId={}", connection.nodeId());
            return;
        }
        JudgeActiveTaskRegistry.HeartbeatOutcome outcome = activeTasks.heartbeat(
                heartbeat.submissionId(), connection.keyId(), connection.nodeId(),
                heartbeat.claimToken(), System.nanoTime());
        if (outcome == JudgeActiveTaskRegistry.HeartbeatOutcome.REJECTED) {
            log.info("拒绝任务心跳 submissionId={} nodeId={}",
                    heartbeat.submissionId(), connection.nodeId());
            connection.send(JudgeWsMessageType.TASK_CANCELLED,
                    new JudgeTaskCancelled(heartbeat.submissionId(), heartbeat.claimToken(),
                            "heartbeat rejected"));
        } else if (outcome == JudgeActiveTaskRegistry.HeartbeatOutcome.IGNORED) {
            log.debug("忽略首个测试点之后的任务心跳 submissionId={} nodeId={}",
                    heartbeat.submissionId(), connection.nodeId());
        }
    }

    private void handleResult(JudgeConnection connection, JudgeWsMessage envelope) {
        JudgeTaskResult result = convert(envelope.payload(), JudgeTaskResult.class);
        if (result == null || result.submissionId() == null) {
            connection.send(JudgeWsMessageType.TASK_RESULT_ACK,
                    new JudgeTaskResultAck(null, null, false, 1000, "结果缺少 submissionId", false));
            return;
        }
        Optional<ActiveJudgeTask> active = activeTasks.find(result.submissionId());
        if (active.isPresent() && !active.get().keyId().equals(connection.keyId())) {
            connection.send(JudgeWsMessageType.TASK_RESULT_ACK,
                    new JudgeTaskResultAck(result.submissionId(), result.claimToken(),
                            false, 1005, "任务不属于当前判题 key", false));
            return;
        }
        int totalCases = active.map(ActiveJudgeTask::totalCases).orElse(result.cases().size());
        try {
            judgeResultService.apply(result.submissionId(), connection.keyId(), toJudgeResult(result));
            if (active.isPresent()) {
                activeTasks.removeIfCurrent(result.submissionId(), result.claimToken());
                completed.put(result.submissionId(), result.status(), result.cases(),
                        result.timeUsedMs(), result.memoryUsedKb(), totalCases);
            }
            connection.send(JudgeWsMessageType.TASK_RESULT_ACK,
                    new JudgeTaskResultAck(result.submissionId(), result.claimToken(),
                            true, 0, "ok", false));
            dispatcher.taskFinished(connection, result.submissionId());
            log.info("远程判题完成 submissionId={} status={} nodeId={}",
                    result.submissionId(), result.status(), connection.nodeId());
        } catch (BusinessException ex) {
            boolean retryable = ex.errorCode().code() == 1500;
            if (!retryable) {
                activeTasks.removeIfCurrent(result.submissionId(), result.claimToken());
                connection.release(result.submissionId());
            }
            connection.send(JudgeWsMessageType.TASK_RESULT_ACK,
                    new JudgeTaskResultAck(result.submissionId(), result.claimToken(),
                            false, ex.errorCode().code(), ex.getMessage(), retryable));
            if (!retryable) {
                dispatcher.taskFinished(connection, result.submissionId());
            }
        } catch (RuntimeException ex) {
            log.error("处理判题结果失败 submissionId={}", result.submissionId(), ex);
            connection.send(JudgeWsMessageType.TASK_RESULT_ACK,
                    new JudgeTaskResultAck(result.submissionId(), result.claimToken(),
                            false, 1500, "服务器内部错误", true));
        }
    }

    private void handleRelease(JudgeConnection connection, JudgeWsMessage envelope) {
        JudgeTaskRelease release = convert(envelope.payload(), JudgeTaskRelease.class);
        if (release == null || release.submissionId() == null) {
            return;
        }
        activeTasks.removeIfCurrent(release.submissionId(), release.claimToken());
        judgeTaskService.release(release.submissionId(), release.claimToken());
        connection.release(release.submissionId());
        dispatcher.wakeUp();
    }

    private JudgeResult toJudgeResult(JudgeTaskResult result) {
        return new JudgeResult(result.claimToken(), result.status(), result.timeUsedMs(),
                result.memoryUsedKb(), result.compileMessage(), result.judgeMessage(), result.cases());
    }

    private List<Language> missingLanguages(List<Language> actual) {
        Set<Language> provided = new HashSet<>(actual);
        return properties.getLanguages().keySet().stream()
                .filter(language -> !provided.contains(language))
                .toList();
    }

    private <T> T convert(Object payload, Class<T> type) {
        if (payload == null) {
            return null;
        }
        try {
            return json.convertValue(payload, type);
        } catch (RuntimeException ex) {
            log.warn("WebSocket payload 转换失败 type={}: {}", type.getSimpleName(), ex.getMessage());
            return null;
        }
    }

    private void sendErrorAndClose(WebSocketSession session, String message) {
        CloseStatus status = CloseStatus.POLICY_VIOLATION.withReason(closeReason(message));
        Object attribute = session.getAttributes().get(CONNECTION_ATTRIBUTE);
        if (attribute instanceof JudgeConnection connection) {
            connection.send(JudgeWsMessageType.ERROR, new JudgeWsError(1000, message));
            connection.close(status);
        } else {
            closeQuietly(session, status);
        }
    }

    private String closeReason(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= 100 ? message : message.substring(0, 100);
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception ignored) {
            // The container will clean up.
        }
    }
}
