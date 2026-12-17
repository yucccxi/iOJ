package me.iynotuo.judge.problem.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ProblemProperties;
import me.iynotuo.judge.problem.dto.TestcaseDetailVO;
import me.iynotuo.judge.problem.dto.TestcaseRequest;
import me.iynotuo.judge.problem.dto.TestcaseSummaryVO;
import me.iynotuo.judge.security.LoginUser;
import me.iynotuo.judge.testcase.model.TestcaseContent;
import me.iynotuo.judge.testcase.model.TestcaseInfo;
import me.iynotuo.judge.testcase.model.TestcaseInput;
import me.iynotuo.judge.testcase.repository.TestcaseLimitExceededException;
import me.iynotuo.judge.testcase.repository.TestcaseNotFoundException;
import me.iynotuo.judge.testcase.repository.TestcaseRepository;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * CRUD for hidden test cases. Every method checks that the caller is the author or an administrator;
 * write operations additionally require the problem to be in DRAFT.
 */
@Service
public class TestcaseService {

    private final ProblemService problemService;
    private final TestcaseRepository testcaseRepository;
    private final ProblemProperties properties;

    public TestcaseService(ProblemService problemService,
                           TestcaseRepository testcaseRepository,
                           ProblemProperties properties) {
        this.problemService = problemService;
        this.testcaseRepository = testcaseRepository;
        this.properties = properties;
    }

    public List<TestcaseSummaryVO> list(LoginUser current, Long problemId) {
        problemService.assertManageable(current, problemId);
        return testcaseRepository.list(problemId).stream().map(this::toSummary).toList();
    }

    public TestcaseDetailVO get(LoginUser current, Long problemId, Long testcaseId) {
        problemService.assertManageable(current, problemId);
        TestcaseContent content = testcaseRepository.findContent(problemId, testcaseId)
                .orElseThrow(() -> BusinessException.of(ErrorCode.TESTCASE_NOT_FOUND));
        return new TestcaseDetailVO(Long.toString(content.id()), content.ordinal(),
                content.input(), content.output());
    }

    public TestcaseSummaryVO add(LoginUser current, Long problemId, TestcaseRequest request) {
        problemService.assertEditable(current, problemId);
        validate(request);
        TestcaseInfo info;
        try {
            info = testcaseRepository.add(problemId, request.input(), request.output(),
                    properties.getMaxTestcases());
        } catch (TestcaseLimitExceededException ex) {
            throw BusinessException.of(ErrorCode.TESTCASE_LIMIT_EXCEEDED);
        }
        if (!problemService.exists(problemId)) {
            try {
                testcaseRepository.delete(problemId, info.id());
            } catch (RuntimeException ignored) {
                // The problem deletion will remove the directory; this is a best-effort cleanup.
            }
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        return toSummary(info);
    }

    /**
     * Replaces all test cases at once, which suits the upload-then-save-once client flow.
     */
    public List<TestcaseSummaryVO> replace(LoginUser current, Long problemId, List<TestcaseRequest> requests) {
        problemService.assertEditable(current, problemId);
        if (requests.size() > properties.getMaxTestcases()) {
            throw BusinessException.of(ErrorCode.TESTCASE_LIMIT_EXCEEDED);
        }
        requests.forEach(this::validate);
        List<TestcaseInput> inputs = requests.stream()
                .map(request -> new TestcaseInput(request.input(), request.output()))
                .toList();
        List<TestcaseInfo> infos = testcaseRepository.replace(problemId, inputs);
        if (!problemService.exists(problemId)) {
            try {
                testcaseRepository.deleteProblem(problemId);
            } catch (RuntimeException ignored) {
                // The problem deletion will remove the directory; this is a best-effort cleanup.
            }
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        return infos.stream().map(this::toSummary).toList();
    }

    public void delete(LoginUser current, Long problemId, Long testcaseId) {
        problemService.assertEditable(current, problemId);
        try {
            testcaseRepository.delete(problemId, testcaseId);
        } catch (TestcaseNotFoundException ex) {
            throw BusinessException.of(ErrorCode.TESTCASE_NOT_FOUND);
        }
    }

    private TestcaseSummaryVO toSummary(TestcaseInfo info) {
        TestcaseSummaryVO summary = new TestcaseSummaryVO();
        summary.setId(Long.toString(info.id()));
        summary.setOrdinal(info.ordinal());
        summary.setInputBytes(info.inputBytes());
        summary.setOutputBytes(info.outputBytes());
        summary.setCreatedAt(info.createdAt());
        return summary;
    }

    private void validate(TestcaseRequest request) {
        int maxBytes = properties.getMaxTestcaseBytes();
        if (request.input().getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST,
                    "测试点输入不能超过 " + maxBytes + " 字节");
        }
        if (request.output().getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST,
                    "测试点输出不能超过 " + maxBytes + " 字节");
        }
    }
}
