package me.iynotuo.judge.protocol;

/**
 * Answer to {@link JudgePing}.
 *
 * @param nonce nonce from the ping
 */
public record JudgePong(long nonce) {
}
