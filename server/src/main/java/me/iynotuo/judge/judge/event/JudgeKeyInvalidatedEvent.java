package me.iynotuo.judge.judge.event;

/**
 * Signals that a judge key was disabled or deleted and its WebSocket connections must close.
 *
 * @param keyId invalidated key id
 */
public record JudgeKeyInvalidatedEvent(Long keyId) {
}
