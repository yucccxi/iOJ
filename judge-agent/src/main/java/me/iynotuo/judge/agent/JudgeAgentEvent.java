package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeWsMessage;

/**
 * Event delivered from the WebSocket reader to the agent runner.
 *
 * @param message      decoded message, or {@code null} for a disconnect event
 * @param disconnected whether the connection was lost
 */
public record JudgeAgentEvent(JudgeWsMessage message, boolean disconnected) {

    public static JudgeAgentEvent disconnectedEvent() {
        return new JudgeAgentEvent(null, true);
    }

    public static JudgeAgentEvent message(JudgeWsMessage message) {
        return new JudgeAgentEvent(message, false);
    }
}
