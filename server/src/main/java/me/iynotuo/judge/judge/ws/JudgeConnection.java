package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.protocol.JudgeHello;
import me.iynotuo.judge.protocol.JudgeWsMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One registered agent WebSocket.
 *
 * <p>Inbound messages are processed by a single-thread executor per connection, preserving their
 * order while keeping database work off the WebSocket container thread. Outbound sends use
 * Spring's concurrent session decorator because a raw {@link WebSocketSession} is not thread-safe.</p>
 */
final class JudgeConnection {

    private static final Logger log = LoggerFactory.getLogger(JudgeConnection.class);

    private final WebSocketSession rawSession;
    private final WebSocketSession session;
    private final JsonMapper json;
    private final Long keyId;
    private final JudgeHello hello;
    private final LocalDateTime keyExpiresAt;
    private final int maxConcurrency;
    private final Set<Long> activeSubmissionIds = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastSeenNanos = new AtomicLong(System.nanoTime());
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutorService inbound;

    JudgeConnection(WebSocketSession rawSession,
                    WebSocketSession session,
                    JsonMapper json,
                    Long keyId,
                    JudgeHello hello,
                    LocalDateTime keyExpiresAt) {
        this.rawSession = rawSession;
        this.session = session;
        this.json = json;
        this.keyId = keyId;
        this.hello = hello;
        this.keyExpiresAt = keyExpiresAt;
        this.maxConcurrency = Math.max(1, hello.maxConcurrency());
        this.inbound = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "judge-ws-" + hello.nodeId());
            thread.setDaemon(true);
            return thread;
        });
    }

    String sessionId() {
        return rawSession.getId();
    }

    Long keyId() {
        return keyId;
    }

    String nodeId() {
        return hello.nodeId();
    }

    int maxConcurrency() {
        return maxConcurrency;
    }

    int inFlight() {
        return activeSubmissionIds.size();
    }

    Set<Long> activeSubmissionIds() {
        return Set.copyOf(activeSubmissionIds);
    }

    boolean tryAcquire(Long submissionId) {
        if (activeSubmissionIds.size() >= maxConcurrency) {
            return false;
        }
        return activeSubmissionIds.add(submissionId);
    }

    void release(Long submissionId) {
        activeSubmissionIds.remove(submissionId);
    }

    void touch() {
        lastSeenNanos.set(System.nanoTime());
    }

    boolean isStale(long nowNanos, long offlineNanos) {
        return nowNanos - lastSeenNanos.get() > offlineNanos;
    }

    boolean isKeyExpired(LocalDateTime now) {
        return keyExpiresAt != null && !keyExpiresAt.isAfter(now);
    }

    void submit(Runnable runnable) {
        if (closed.get()) {
            return;
        }
        try {
            inbound.execute(runnable);
        } catch (RuntimeException ex) {
            log.debug("连接已关闭，丢弃入站消息 nodeId={}", nodeId());
        }
    }

    boolean send(String type, Object payload) {
        if (closed.get() || !session.isOpen()) {
            return false;
        }
        try {
            session.sendMessage(new TextMessage(json.writeValueAsString(
                    new JudgeWsMessage(type, payload))));
            return true;
        } catch (IOException | RuntimeException ex) {
            log.warn("发送 WebSocket 消息失败 nodeId={} type={}: {}", nodeId(), type, ex.getMessage());
            close(CloseStatus.SERVER_ERROR.withReason("send failed"));
            return false;
        }
    }

    void close(CloseStatus status) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            session.close(status);
        } catch (IOException ex) {
            log.debug("关闭 WebSocket 失败 nodeId={}: {}", nodeId(), ex.getMessage());
        } finally {
            inbound.shutdownNow();
        }
    }

    void shutdown() {
        close(CloseStatus.NORMAL);
        try {
            inbound.awaitTermination(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
