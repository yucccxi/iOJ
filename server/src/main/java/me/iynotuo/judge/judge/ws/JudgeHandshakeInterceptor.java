package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.security.JudgePrincipal;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * Copies the authenticated judge key id into WebSocket session attributes.
 *
 * <p>The servlet security filter chain runs before the WebSocket handshake, so the
 * {@link JudgePrincipal} is available on the handshake thread.</p>
 */
@Component
public class JudgeHandshakeInterceptor implements HandshakeInterceptor {

    public static final String KEY_ID_ATTRIBUTE = "judgeKeyId";

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof JudgePrincipal principal)) {
            return false;
        }
        attributes.put(KEY_ID_ATTRIBUTE, principal.keyId());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // No cleanup needed: the servlet filter chain owns the request-scoped security context.
    }
}
