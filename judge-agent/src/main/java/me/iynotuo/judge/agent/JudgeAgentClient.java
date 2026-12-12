package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeBootstrapConfig;

import java.nio.file.Path;

/**
 * HTTP transport used for startup configuration and test data downloads.
 */
public interface JudgeAgentClient {

    JudgeBootstrapConfig fetchConfig();

    /**
     * Downloads one per-test-case ZIP. A 409 from the server means the task is no longer current.
     */
    void downloadTestcase(Long taskId, String claimToken, long testcaseId, String sha256, Path target)
            throws TestcaseChangedException;
}
