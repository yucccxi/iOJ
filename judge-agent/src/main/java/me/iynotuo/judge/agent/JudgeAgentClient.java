package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeBootstrapConfig;
import me.iynotuo.judge.protocol.JudgeHeartbeatResponse;
import me.iynotuo.judge.protocol.JudgeNodeHeartbeatResponse;
import me.iynotuo.judge.protocol.JudgeNodeInfo;
import me.iynotuo.judge.protocol.JudgeResult;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.Language;

import java.nio.file.Path;
import java.util.List;

/**
 * Transport used by the agent loop.
 */
public interface JudgeAgentClient {

    JudgeBootstrapConfig fetchConfig();

    List<JudgeTask> claim(int maxTasks, List<Language> languages);

    /**
     * Downloads one per-test-case ZIP. A 409 from the server means the test case changed after the
     * task was claimed and the task must be claimed again.
     */
    void downloadTestcase(Long taskId, String claimToken, long testcaseId, String sha256, Path target)
            throws TestcaseChangedException;

    JudgeNodeHeartbeatResponse heartbeatNode(JudgeNodeInfo info);

    JudgeHeartbeatResponse heartbeatTask(Long taskId, String claimToken);

    void reportResult(Long taskId, JudgeResult result);

    void release(Long taskId, String claimToken, String reason);
}
