package me.iynotuo.judge.protocol;

import java.util.List;

/**
 * First message sent by an agent after the WebSocket handshake.
 *
 * @param protocolVersion protocol version understood by the agent
 * @param nodeId          unique id of the agent instance
 * @param hostname        host name, for operators
 * @param version         agent version
 * @param languages       languages the agent can judge
 * @param maxConcurrency  maximum number of tasks the agent runs at once
 * @param isolateVersion  isolate version reported by the host, or {@code null}
 */
public record JudgeHello(int protocolVersion,
                         String nodeId,
                         String hostname,
                         String version,
                         List<Language> languages,
                         int maxConcurrency,
                         String isolateVersion) {

    public JudgeHello {
        languages = languages == null ? List.of() : List.copyOf(languages);
    }
}
