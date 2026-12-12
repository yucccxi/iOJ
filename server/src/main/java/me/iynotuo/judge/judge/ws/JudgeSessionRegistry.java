package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.judge.event.JudgeKeyInvalidatedEvent;
import me.iynotuo.judge.protocol.JudgeHello;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of authenticated agent connections and connections that have not sent `hello` yet.
 */
@Component
public class JudgeSessionRegistry {

    private static final CloseStatus REPLACED = CloseStatus.POLICY_VIOLATION.withReason("replaced");
    private static final CloseStatus HELLO_TIMEOUT = CloseStatus.POLICY_VIOLATION.withReason("hello timeout");
    private static final CloseStatus KEY_EXPIRED = CloseStatus.POLICY_VIOLATION.withReason("key expired");
    private static final CloseStatus STALE = CloseStatus.SESSION_NOT_RELIABLE.withReason("stale");

    private final ConcurrentHashMap<String, JudgeConnection> byNodeId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, JudgeConnection> byKeyId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JudgeConnection> bySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingSession> pending = new ConcurrentHashMap<>();
    private final JsonMapper json;
    private final ServerJudgeProperties properties;

    public JudgeSessionRegistry(JsonMapper json, ServerJudgeProperties properties) {
        this.json = json;
        this.properties = properties;
    }

    public void trackPending(WebSocketSession session) {
        pending.put(session.getId(), new PendingSession(session,
                System.nanoTime() + properties.getWs().getHelloTimeoutMs() * 1_000_000L));
    }

    /**
     * Registers a connection after hello validation. An existing connection for the same node or
     * key is closed and replaced.
     */
    public JudgeConnection register(WebSocketSession raw,
                                    Long keyId,
                                    JudgeHello hello,
                                    LocalDateTime keyExpiresAt) {
        pending.remove(raw.getId());
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
                raw,
                (int) Math.max(1, properties.getWs().getSendTimeLimitMs()),
                Math.max(1, properties.getWs().getSendBufferBytes()));
        JudgeConnection connection = new JudgeConnection(
                raw, decorated, json, keyId, hello, keyExpiresAt);

        JudgeConnection oldNode = byNodeId.get(hello.nodeId());
        if (oldNode != null && !oldNode.sessionId().equals(connection.sessionId())) {
            oldNode.close(REPLACED);
        }
        JudgeConnection oldKey = byKeyId.get(keyId);
        if (oldKey != null && !oldKey.sessionId().equals(connection.sessionId())) {
            oldKey.close(REPLACED);
        }
        byNodeId.put(hello.nodeId(), connection);
        byKeyId.put(keyId, connection);
        bySessionId.put(connection.sessionId(), connection);
        return connection;
    }

    /**
     * Removes a connection by session id. The returned connection may already have been replaced
     * by a newer connection for the same node; callers use its active task ids to requeue only the
     * tasks that belonged to this connection.
     */
    public Optional<JudgeConnection> remove(WebSocketSession raw) {
        pending.remove(raw.getId());
        JudgeConnection connection = bySessionId.remove(raw.getId());
        if (connection == null) {
            return Optional.empty();
        }
        byNodeId.remove(connection.nodeId(), connection);
        byKeyId.remove(connection.keyId(), connection);
        connection.shutdown();
        return Optional.of(connection);
    }

    public Optional<JudgeConnection> findByNodeId(String nodeId) {
        return Optional.ofNullable(byNodeId.get(nodeId));
    }

    public int inFlight(String nodeId) {
        JudgeConnection connection = byNodeId.get(nodeId);
        return connection == null ? 0 : connection.inFlight();
    }

    public Optional<JudgeConnection> findByKeyId(Long keyId) {
        return Optional.ofNullable(byKeyId.get(keyId));
    }

    public Collection<JudgeConnection> connections() {
        return List.copyOf(byNodeId.values());
    }

    @EventListener
    public void onKeyInvalidated(JudgeKeyInvalidatedEvent event) {
        closeByKeyId(event.keyId());
    }

    public void closeByKeyId(Long keyId) {
        JudgeConnection connection = byKeyId.get(keyId);
        if (connection != null) {
            connection.close(KEY_EXPIRED);
        }
    }

    /**
     * Closes pending handshakes that never sent hello and stale/expired-key connections.
     */
    public void closeInvalidConnections() {
        long now = System.nanoTime();
        for (PendingSession item : pending.values()) {
            if (item.deadlineNanos() <= now && pending.remove(item.session().getId(), item)) {
                closeQuietly(item.session(), HELLO_TIMEOUT);
            }
        }
        long offlineNanos = Math.max(1, properties.getDispatch().getNodeOfflineSeconds()) * 1_000_000_000L;
        LocalDateTime nowWall = LocalDateTime.now();
        for (JudgeConnection connection : connections()) {
            if (connection.isKeyExpired(nowWall)) {
                connection.close(KEY_EXPIRED);
            } else if (connection.isStale(now, offlineNanos)) {
                connection.close(STALE);
            }
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception ignored) {
            // The container will clean up eventually.
        }
    }

    private record PendingSession(WebSocketSession session, long deadlineNanos) {
    }
}
