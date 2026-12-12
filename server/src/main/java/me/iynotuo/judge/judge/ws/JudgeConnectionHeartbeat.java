package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.protocol.JudgePing;
import me.iynotuo.judge.protocol.JudgeWsMessageType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Application-level liveness check. It is not a task heartbeat and never touches the database.
 */
@Component
public class JudgeConnectionHeartbeat {

    private final JudgeSessionRegistry sessions;

    public JudgeConnectionHeartbeat(JudgeSessionRegistry sessions) {
        this.sessions = sessions;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.ws.ping-interval-ms:15000}")
    public void ping() {
        sessions.closeInvalidConnections();
        long nonce = ThreadLocalRandom.current().nextLong();
        for (JudgeConnection connection : sessions.connections()) {
            connection.send(JudgeWsMessageType.PING, new JudgePing(nonce));
        }
    }
}
