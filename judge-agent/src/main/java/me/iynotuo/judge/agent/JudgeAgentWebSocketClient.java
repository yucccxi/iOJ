package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeHello;
import me.iynotuo.judge.protocol.JudgeWsMessage;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Long-lived WebSocket transport for the agent control plane.
 *
 * <p>The client owns reconnect and framing concerns. Business handling stays in
 * {@link AgentRunner}, which consumes {@link JudgeAgentEvent}s from {@link #nextEvent()}.</p>
 */
@Component
public class JudgeAgentWebSocketClient {

    private static final Logger log = LoggerFactory.getLogger(JudgeAgentWebSocketClient.class);

    private final AgentProperties properties;
    private final JsonMapper json;
    private final HttpClient httpClient;
    private final BlockingQueue<JudgeAgentEvent> events = new LinkedBlockingQueue<>();
    private final AtomicReference<WebSocket> socket = new AtomicReference<>();
    private final AtomicBoolean connected = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean fatal = new AtomicBoolean();
    private final Object sendLock = new Object();

    private volatile Thread loopThread;
    private volatile JudgeHello hello;

    public JudgeAgentWebSocketClient(AgentProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, properties.getWsConnectTimeoutSeconds())))
                .build();
    }

    public void start(JudgeHello hello) {
        this.hello = hello;
        if (!running.compareAndSet(false, true)) {
            return;
        }
        loopThread = new Thread(this::connectLoop, "judge-agent-ws");
        loopThread.start();
    }

    public void stop() {
        running.set(false);
        WebSocket current = socket.getAndSet(null);
        if (current != null) {
            try {
                current.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown").join();
            } catch (RuntimeException ignored) {
                current.abort();
            }
        }
        Thread thread = loopThread;
        if (thread != null) {
            thread.interrupt();
        }
        connected.set(false);
    }

    /**
     * Blocks until the next inbound message or disconnect event.
     */
    public JudgeAgentEvent nextEvent() throws InterruptedException {
        return events.take();
    }

    public boolean isConnected() {
        return connected.get();
    }

    public boolean isFatal() {
        return fatal.get();
    }

    public <T> T convert(Object payload, Class<T> type) {
        return json.convertValue(payload, type);
    }

    /**
     * Sends one JSON envelope. Returns {@code false} when the connection is down.
     */
    public boolean send(String type, Object payload) {
        WebSocket current = socket.get();
        if (!connected.get() || current == null) {
            return false;
        }
        try {
            String text = json.writeValueAsString(new JudgeWsMessage(type, payload));
            synchronized (sendLock) {
                current.sendText(text, true).join();
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("发送 WebSocket 消息失败 type={}: {}", type, ex.getMessage());
            current.abort();
            return false;
        }
    }

    private void connectLoop() {
        long attempt = 0;
        while (running.get()) {
            CountDownLatch closed = new CountDownLatch(1);
            try {
                WebSocket webSocket = httpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.max(1, properties.getWsConnectTimeoutSeconds())))
                        .header("Authorization", "Bearer " + properties.getKey().trim())
                        .buildAsync(URI.create(websocketUrl()), new Listener(closed))
                        .get(Math.max(1, properties.getWsConnectTimeoutSeconds()), TimeUnit.SECONDS);
                socket.set(webSocket);
                connected.set(true);
                attempt = 0;
                boolean helloQueued = send(JudgeWsMessageType.HELLO, hello);
                if (!helloQueued) {
                    throw new IllegalStateException("发送 hello 失败");
                }
                log.info("已连接主服务器 WebSocket nodeId={} url={}",
                        hello.nodeId(), websocketUrl());
                closed.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof WebSocketHandshakeException handshake) {
                    int status = handshake.getResponse().statusCode();
                    if (status == 401 || status == 403) {
                        fatal.set(true);
                        running.set(false);
                        log.error("主服务器拒绝 WebSocket 握手 HTTP {}，请检查 IOJ_JUDGE_KEY", status);
                    } else {
                        log.warn("连接主服务器 WebSocket 失败: HTTP {}", status);
                    }
                } else {
                    log.warn("连接主服务器 WebSocket 失败: {}", ex.getMessage());
                }
            } finally {
                connected.set(false);
                socket.set(null);
                events.offer(JudgeAgentEvent.disconnectedEvent());
            }
            if (!running.get()) {
                break;
            }
            attempt++;
            sleep(backoff(attempt));
        }
    }

    private long backoff(long attempt) {
        long min = Math.max(100, properties.getWsReconnectMinMs());
        long max = Math.max(min, properties.getWsReconnectMaxMs());
        long base = Math.min(max, min * Math.max(1, Math.min(8, attempt)));
        return base + ThreadLocalRandom.current().nextLong(0, 300);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private String websocketUrl() {
        String base = properties.getServerUrl();
        if (base == null || base.isBlank()) {
            base = "http://127.0.0.1:8080";
        }
        String ws = base.startsWith("https://")
                ? "wss://" + base.substring("https://".length())
                : base.startsWith("http://")
                ? "ws://" + base.substring("http://".length())
                : base;
        if (ws.endsWith("/")) {
            ws = ws.substring(0, ws.length() - 1);
        }
        return ws + "/internal/judge/ws";
    }

    private final class Listener implements WebSocket.Listener {

        private final CountDownLatch closed;
        private final StringBuilder fragments = new StringBuilder();

        private Listener(CountDownLatch closed) {
            this.closed = closed;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) {
                String payload = fragments.toString();
                fragments.setLength(0);
                try {
                    JudgeWsMessage message = json.readValue(payload, JudgeWsMessage.class);
                    events.offer(JudgeAgentEvent.message(message));
                } catch (RuntimeException ex) {
                    log.warn("解析主服务器 WebSocket 消息失败: {}", ex.getMessage());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            webSocket.sendPong(message);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            connected.set(false);
            socket.compareAndSet(webSocket, null);
            closed.countDown();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("主服务器 WebSocket 错误: {}", error.getMessage());
            connected.set(false);
            socket.compareAndSet(webSocket, null);
            closed.countDown();
        }
    }
}
