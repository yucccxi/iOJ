package me.iynotuo.judge.protocol;

/**
 * Envelope for every message exchanged on the internal judge WebSocket.
 *
 * <p>The server and the agent both serialize this record. The receiver first reads
 * {@link #type()} and then converts {@link #payload()} to the concrete record for that type.</p>
 *
 * @param type    one of {@link JudgeWsMessageType}
 * @param payload message body; may be {@code null}
 */
public record JudgeWsMessage(String type, Object payload) {
}
