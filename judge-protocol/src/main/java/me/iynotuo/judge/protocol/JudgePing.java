package me.iynotuo.judge.protocol;

/**
 * Application-level ping. The agent must answer with {@link JudgePong}.
 *
 * @param nonce value echoed back by the agent
 */
public record JudgePing(long nonce) {
}
