package me.iynotuo.judge.judge.ws;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Registers the internal agent WebSocket endpoint.
 */
@Configuration
@EnableWebSocket
public class JudgeWebSocketConfig implements WebSocketConfigurer {

    private final JudgeWebSocketHandler handler;
    private final JudgeHandshakeInterceptor handshakeInterceptor;

    public JudgeWebSocketConfig(JudgeWebSocketHandler handler,
                                JudgeHandshakeInterceptor handshakeInterceptor) {
        this.handler = handler;
        this.handshakeInterceptor = handshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/internal/judge/ws")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}
