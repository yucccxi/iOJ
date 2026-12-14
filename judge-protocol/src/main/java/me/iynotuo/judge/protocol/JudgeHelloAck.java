package me.iynotuo.judge.protocol;

/**
 * Successful response to {@link JudgeHello}.
 *
 * @param protocolVersion          server protocol version
 * @param nodeId                   registered node id
 * @param serverTimeEpochMs        server wall-clock time in epoch milliseconds
 * @param initialLeaseMs           initial in-memory lease granted to a dispatched task
 * @param progressLeaseMultiplier  multiplier applied to the effective problem time limit
 * @param progressLeaseExtraMs     extra lease time added after each completed case
 * @param pingIntervalMs           application-level ping interval
 * @param taskHeartbeatIntervalMs  setup-phase task heartbeat interval; 0 disables heartbeats
 */
public record JudgeHelloAck(int protocolVersion,
                            String nodeId,
                            long serverTimeEpochMs,
                            long initialLeaseMs,
                            double progressLeaseMultiplier,
                            long progressLeaseExtraMs,
                            long pingIntervalMs,
                            long taskHeartbeatIntervalMs) {
}
