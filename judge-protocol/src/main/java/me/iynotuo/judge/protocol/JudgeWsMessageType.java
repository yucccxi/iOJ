package me.iynotuo.judge.protocol;

/**
 * Message type names used in {@link JudgeWsMessage#type()}.
 */
public final class JudgeWsMessageType {

    public static final String HELLO = "hello";
    public static final String HELLO_ACK = "hello_ack";
    public static final String TASK = "task";
    public static final String CASE_PROGRESS = "case_progress";
    public static final String TASK_HEARTBEAT = "task_heartbeat";
    public static final String TASK_RESULT = "task_result";
    public static final String TASK_RESULT_ACK = "task_result_ack";
    public static final String TASK_CANCELLED = "task_cancelled";
    public static final String TASK_RELEASE = "task_release";
    public static final String PING = "ping";
    public static final String PONG = "pong";
    public static final String ERROR = "error";

    private JudgeWsMessageType() {
    }
}
