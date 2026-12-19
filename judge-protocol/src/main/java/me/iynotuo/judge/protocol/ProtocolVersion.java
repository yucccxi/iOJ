package me.iynotuo.judge.protocol;

/**
 * Version of the internal judge protocol.
 *
 * <p>The server returns this value in the startup bootstrap config, and the agent rejects a mismatch
 * before claiming any work. The {@code protocolVersion} fields in claim and heartbeat requests are
 * currently diagnostic; the server does not enforce them.</p>
 */
public final class ProtocolVersion {

    /**
     * Current protocol version. Bump it when a change is not backward compatible.
     *
     * <p>Version 2 requires test data bundles to be ZIP archives; the legacy JSON bundle fallback
     * was removed. Version 3 adds the problem id to every task and the SHA-256 of the ZIP bundle so
     * agents can cache test data. Version 4 removes the always-empty inline {@code testcases} and
     * redundant {@code testcaseBundleUrl} fields. Version 5 replaces the whole-problem bundle with
     * per-test-case ZIP references so the agent can cache and download individual test cases.
     * Version 6 replaces HTTP claim/heartbeat/result/release with the WebSocket protocol and moves
     * task leases and per-case progress into server memory. Version 7 adds the setup-phase
     * {@code task_heartbeat} message. Version 8 adds interactive problems: {@code JudgeTask}
     * carries {@code problemType} and {@code interactorCode}, and the bootstrap configuration
     * replaces {@code checkerEnabled} with a separate {@code interactorProbeCommands} list;
     * server and all agents must be upgraded together.</p>
     */
    public static final int CURRENT = 8;

    private ProtocolVersion() {
    }
}
