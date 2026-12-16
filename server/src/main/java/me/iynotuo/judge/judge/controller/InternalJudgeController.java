package me.iynotuo.judge.judge.controller;

import jakarta.servlet.http.HttpServletResponse;
import me.iynotuo.judge.common.api.ApiResponse;
import me.iynotuo.judge.judge.service.JudgeBootstrapService;
import me.iynotuo.judge.judge.service.JudgeTaskService;
import me.iynotuo.judge.protocol.JudgeBootstrapConfig;
import me.iynotuo.judge.security.JudgePrincipal;
import me.iynotuo.judge.testcase.model.TestcaseBundle;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * Internal HTTP endpoints that remain after the move to WebSocket.
 *
 * <p>Configuration and test data are still fetched over HTTP; task dispatch, progress, results,
 * release and liveness all use {@code /internal/judge/ws}. Authentication is the judge API key.</p>
 */
@RestController
@RequestMapping("/internal/judge")
public class InternalJudgeController {

    private final JudgeTaskService judgeTaskService;
    private final JudgeBootstrapService judgeBootstrapService;

    public InternalJudgeController(JudgeTaskService judgeTaskService,
                                   JudgeBootstrapService judgeBootstrapService) {
        this.judgeTaskService = judgeTaskService;
        this.judgeBootstrapService = judgeBootstrapService;
    }

    @GetMapping("/config")
    public ApiResponse<JudgeBootstrapConfig> config() {
        return ApiResponse.ok(judgeBootstrapService.bootstrapConfig());
    }

    @GetMapping("/tasks/{submissionId}/testcases/{testcaseId}")
    public void testcase(@AuthenticationPrincipal JudgePrincipal principal,
                         @PathVariable Long submissionId,
                         @PathVariable Long testcaseId,
                         @RequestParam("claimToken") String claimToken,
                         @RequestParam("sha256") String sha256,
                         HttpServletResponse response) throws IOException {
        TestcaseBundle bundle = judgeTaskService.testcaseBundle(
                submissionId, principal.keyId(), claimToken, testcaseId, sha256);
        try (bundle) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setContentType("application/zip");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"testcase-" + testcaseId + ".zip\"");
            response.setContentLengthLong(bundle.size());
            bundle.stream().transferTo(response.getOutputStream());
        }
    }
}
