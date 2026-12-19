package me.iynotuo.judge.config;

import lombok.Getter;
import lombok.Setter;
import me.iynotuo.judge.protocol.Language;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Server-side judge dispatch configuration.
 *
 * <p>The server only dispatches work to remote agents and persists their results. Execution
 * settings such as the isolate binary, sandbox limits, checker commands and compile timeouts are
 * configured on the agent through its own {@code JudgeProperties}.</p>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "ioj.judge")
public class ServerJudgeProperties {

    /**
     * Settings for remote task dispatch and lease management.
     */
    private Dispatch dispatch = new Dispatch();

    /**
     * WebSocket transport settings for the agent connection.
     */
    private Ws ws = new Ws();

    /**
     * Language command snapshots sent to agents in each claim and shown by the public meta endpoint.
     */
    private Map<Language, LanguageConfig> languages = new EnumMap<>(Language.class);

    /**
     * Settings the server sends to an agent so it can verify the custom checker compiler.
     */
    private Checker checker = new Checker();

    /**
     * Settings the server sends to an agent so it can verify the interactor compiler.
     */
    private Interactor interactor = new Interactor();

    /**
     * Configuration for a single language.
     */
    @Getter
    @Setter
    public static class LanguageConfig {

        private String displayName;

        private String sourceFile;

        /**
         * Compile command; empty for interpreted languages that need no compilation.
         */
        private String compileCommand;

        /**
         * Run command; may contain the placeholders supported by the agent.
         */
        private String runCommand;

        /**
         * Wrapper for the run command; {@code {command}} is replaced by the run command.
         */
        private String runWrapper = "exec {command}";

        /**
         * Time multiplier that compensates for fixed overhead such as JVM startup.
         */
        private double timeMultiplier = 1.0;

        /**
         * Number of processes/threads allowed in the Isolate sandbox while running this language.
         */
        private Integer isolateProcesses;

        /**
         * Extra memory (MB) reserved for the runtime itself, on top of the problem limit.
         */
        private Integer isolateMemoryExtraMb;

        /**
         * Whether the source file must be copied into each run directory even when a compile command
         * is configured. This is needed for interpreted languages such as Python.
         */
        private boolean copySourceToRun;

        /**
         * Commands the agent runs at startup to verify this language's toolchain.
         */
        private List<String> probeCommands = new ArrayList<>();
    }

    /**
     * Remote dispatch settings: how long an agent owns a task and when the server reaps it.
     */
    @Getter
    @Setter
    public static class Dispatch {

        /**
         * Initial in-memory lease granted when a task is pushed to an agent.
         */
        private long initialLeaseMs = 20_000;

        /**
         * Multiplier applied to the effective problem time limit after each completed test case.
         */
        private double progressLeaseMultiplier = 2.0;

        /**
         * Extra lease time added after each completed test case.
         */
        private long progressLeaseExtraMs = 10_000;

        /**
         * Setup-phase task heartbeat interval advertised to agents. Zero disables heartbeats.
         */
        private long taskHeartbeatIntervalMs = 5_000;

        /**
         * Lease granted for each setup-phase task heartbeat.
         */
        private long taskHeartbeatLeaseMs = 30_000;

        /**
         * Maximum time a task may stay in setup before its first case result.
         */
        private long setupMaxMs = 600_000;

        /**
         * How often the server expires in-memory leases, in milliseconds.
         */
        private long leaseScanIntervalMs = 1_000;

        /**
         * Fallback dispatch interval when no event wakes the dispatcher.
         */
        private long dispatchIntervalMs = 1_000;

        /**
         * Safety-net interval for re-reading PENDING ids from the database.
         */
        private long reconcileIntervalMs = 30_000;

        /**
         * How long a completed submission remains visible through the progress endpoint.
         */
        private long completedProgressRetentionMs = 60_000;

        /**
         * How often the completed progress cache is purged.
         */
        private long progressCleanupIntervalMs = 10_000;

        /**
         * How many times a task may be claimed before it is failed instead of requeued.
         */
        private int maxAttempts = 3;

        /**
         * A node whose last WebSocket activity is older than this is marked offline.
         */
        private long nodeOfflineSeconds = 90;

        /**
         * How many submissions one startup-recovery page reads. Recovery runs before claims are
         * accepted, so a large backlog is processed in bounded batches instead of one huge query.
         */
        private int recoveryBatchSize = 500;

        /**
         * Whether to rebuild the in-memory pending queue from the database on startup. Disable for
         * processes that only serve metadata or generate documentation and have no database access.
         */
        private boolean startupRecoveryEnabled = true;
    }

    /**
     * WebSocket transport settings for the agent connection.
     */
    @Getter
    @Setter
    public static class Ws {

        /**
         * How often the server sends an application-level ping.
         */
        private long pingIntervalMs = 15_000;

        /**
         * Maximum inbound text message size.
         */
        private int maxMessageBytes = 1_048_576;

        /**
         * Outbound buffer limit used by the concurrent WebSocket session decorator.
         */
        private int sendBufferBytes = 4_194_304;

        /**
         * How long one outbound send may block before the session is closed.
         */
        private long sendTimeLimitMs = 10_000;

        /**
         * How long a new connection may wait before sending hello.
         */
        private long helloTimeoutMs = 5_000;
    }

    /**
     * Custom checker settings that the server forwards in the agent bootstrap config.
     */
    @Getter
    @Setter
    public static class Checker {

        /**
         * Commands the agent runs at startup to verify the checker compiler.
         */
        private List<String> probeCommands = new ArrayList<>();
    }

    /**
     * Interactor settings that the server forwards in the agent bootstrap config.
     */
    @Getter
    @Setter
    public static class Interactor {

        /**
         * Commands the agent runs at startup to verify the interactor compiler.
         */
        private List<String> probeCommands = new ArrayList<>();
    }
}
