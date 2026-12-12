package me.iynotuo.judge.protocol;

/**
 * Protocol or business error sent before the server closes a connection.
 *
 * @param code    error code
 * @param message human-readable explanation
 */
public record JudgeWsError(int code, String message) {
}
