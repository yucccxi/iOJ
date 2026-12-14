package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeBootstrapConfig;

import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/**
 * HTTP transport used for startup configuration and test data downloads.
 */
public interface JudgeAgentClient {

    JudgeBootstrapConfig fetchConfig();

    /**
     * Downloads one per-test-case ZIP. A 409 from the server means the task is no longer current.
     *
     * @param cancelled checked while the response body is being read; when it becomes true the
     *                  download aborts with {@link TaskCancelledException}
     */
    void downloadTestcase(Long taskId, String claimToken, long testcaseId, String sha256, Path target,
                          BooleanSupplier cancelled)
            throws TestcaseChangedException;
}
