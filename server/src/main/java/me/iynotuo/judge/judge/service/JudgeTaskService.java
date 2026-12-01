package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.problem.entity.Problem;
import me.iynotuo.judge.problem.mapper.ProblemMapper;
import me.iynotuo.judge.protocol.JudgeHeartbeatResponse;
import me.iynotuo.judge.protocol.JudgeLanguageConfig;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTaskClaimRequest;
import me.iynotuo.judge.protocol.JudgeTestcaseRef;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.SubmissionStatus;
import me.iynotuo.judge.submission.entity.Submission;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.testcase.TestcaseBundle;
import me.iynotuo.judge.testcase.TestcaseRef;
import me.iynotuo.judge.testcase.TestcaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Claim, heartbeat and release operations for remote judge agents.
 */
@Service
public class JudgeTaskService {

    private static final Logger log = LoggerFactory.getLogger(JudgeTaskService.class);

    private final SubmissionMapper submissionMapper;
    private final ProblemMapper problemMapper;
    private final ServerJudgeProperties judgeProperties;
    private final JudgeKeyService judgeKeyService;
    private final JudgeNodeService judgeNodeService;
    private final TestcaseRepository testcaseRepository;

    public JudgeTaskService(SubmissionMapper submissionMapper,
                            ProblemMapper problemMapper,
                            ServerJudgeProperties judgeProperties,
                            JudgeKeyService judgeKeyService,
                            JudgeNodeService judgeNodeService,
                            TestcaseRepository testcaseRepository) {
        this.submissionMapper = submissionMapper;
        this.problemMapper = problemMapper;
        this.judgeProperties = judgeProperties;
        this.judgeKeyService = judgeKeyService;
        this.judgeNodeService = judgeNodeService;
        this.testcaseRepository = testcaseRepository;
    }

    /**
     * Claims up to {@code maxTasks} pending submissions for one agent.
     *
     * <p>The whole batch runs in one transaction. Each row is locked with {@code FOR UPDATE} before it
     * is marked JUDGING, so two agents cannot claim the same submission.</p>
     */
    @Transactional
    public List<JudgeTask> claim(Long keyId, JudgeTaskClaimRequest request) {
        if (request == null || request.nodeId() == null || request.nodeId().isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "nodeId 不能为空");
        }
        List<Language> languages = request.languages();
        judgeNodeService.ensureNode(request.nodeId(), keyId, languages);

        int limit = Math.min(Math.max(1, request.maxTasks()),
                Math.max(1, judgeProperties.getDispatch().getMaxClaimBatch()));
        int leaseSeconds = Math.max(30, judgeProperties.getDispatch().getLeaseSeconds());
        List<JudgeTask> tasks = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Long id = submissionMapper.lockNextPendingIdForLanguages(languages);
            if (id == null) {
                break;
            }
            String claimToken = UUID.randomUUID().toString().replace("-", "");
            LocalDateTime now = LocalDateTime.now();
            int claimed = submissionMapper.markClaimed(id, keyId, request.nodeId().trim(),
                    claimToken, now, now.plusSeconds(leaseSeconds));
            if (claimed == 0) {
                continue;
            }
            JudgeTask task = buildTask(id, claimToken, leaseSeconds);
            if (task == null) {
                submissionMapper.failClaim(id, claimToken, "题目或测试数据已不可用，无法判题", LocalDateTime.now());
                continue;
            }
            tasks.add(task);
        }
        if (!tasks.isEmpty()) {
            judgeKeyService.touch(keyId);
            log.info("判题任务领取 keyId={} nodeId={} tasks={}", keyId, request.nodeId(), tasks.size());
        }
        return tasks;
    }

    /**
     * Renews a task lease. Returns {@code cancel=true} when the claim is no longer current.
     */
    @Transactional
    public JudgeHeartbeatResponse heartbeat(Long submissionId, String claimToken) {
        int leaseSeconds = Math.max(30, judgeProperties.getDispatch().getLeaseSeconds());
        if (claimToken == null || claimToken.isBlank()) {
            return new JudgeHeartbeatResponse(0, true);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = now.plusSeconds(leaseSeconds);
        int updated = submissionMapper.extendLease(submissionId, claimToken, now, expiresAt);
        if (updated == 0) {
            return new JudgeHeartbeatResponse(0, true);
        }
        return new JudgeHeartbeatResponse(leaseSeconds, false);
    }

    /**
     * Returns an unstarted task to the queue when the agent cannot execute it or shuts down.
     */
    @Transactional
    public void release(Long submissionId, String claimToken) {
        if (claimToken == null || claimToken.isBlank()) {
            return;
        }
        submissionMapper.releaseClaim(submissionId, claimToken);
    }

    private JudgeTask buildTask(Long submissionId, String claimToken, int leaseSeconds) {
        Submission submission = submissionMapper.findById(submissionId);
        if (submission == null) {
            return null;
        }
        Problem problem = problemMapper.findById(submission.getProblemId());
        if (problem == null) {
            return null;
        }
        ServerJudgeProperties.LanguageConfig language = judgeProperties.getLanguages().get(submission.getLanguage());
        if (language == null) {
            return null;
        }
        List<TestcaseRef> refs = testcaseRepository.listRefs(problem.getId());
        if (refs.isEmpty()) {
            return null;
        }
        List<JudgeTestcaseRef> testcaseRefs = refs.stream()
                .map(ref -> new JudgeTestcaseRef(ref.id(), ref.ordinal(), ref.sha256(), ref.size()))
                .toList();
        String checkerCode = problemMapper.findCheckerCode(problem.getId());
        JudgeLanguageConfig languageConfig = new JudgeLanguageConfig(
                language.getSourceFile(),
                language.getCompileCommand(),
                language.getRunCommand(),
                language.getRunWrapper(),
                language.getTimeMultiplier(),
                language.getIsolateProcesses(),
                language.getIsolateMemoryExtraMb(),
                language.isCopySourceToRun(),
                language.getProbeCommands());
        return new JudgeTask(
                submission.getId(),
                submission.getId(),
                problem.getId(),
                claimToken,
                leaseSeconds,
                submission.getLanguage(),
                submission.getCode(),
                problem.getTimeLimitMs() == null ? 1000 : problem.getTimeLimitMs(),
                problem.getMemoryLimitMb() == null ? 256 : problem.getMemoryLimitMb(),
                languageConfig,
                checkerCode,
                testcaseRefs);
    }

    /**
     * Returns one test case bundle for a claimed task.
     *
     * <p>The expected hash fences against test cases being replaced after the task was claimed.
     * A mismatch returns 409 so the agent can claim the task again.</p>
     */
    public TestcaseBundle testcaseBundle(Long submissionId, String claimToken,
                                         Long testcaseId, String expectedSha256) {
        if (claimToken == null || claimToken.isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "claimToken 不能为空");
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "sha256 不能为空");
        }
        Submission submission = submissionMapper.findById(submissionId);
        if (submission == null) {
            throw BusinessException.of(ErrorCode.SUBMISSION_NOT_FOUND);
        }
        if (submission.getStatus() != SubmissionStatus.JUDGING
                || !claimToken.equals(submission.getClaimToken())) {
            throw BusinessException.of(ErrorCode.CONFLICT, "判题任务已被重新领取或已失效");
        }
        TestcaseBundle bundle = testcaseRepository.findBundle(submission.getProblemId(), testcaseId)
                .orElseThrow(() -> BusinessException.of(ErrorCode.CONFLICT, "测试用例已更新，请重新领取任务"));
        if (!expectedSha256.equalsIgnoreCase(bundle.sha256())) {
            try {
                bundle.close();
            } catch (java.io.IOException ignored) {
                // The mismatch is the actionable error; closing is best effort.
            }
            throw BusinessException.of(ErrorCode.CONFLICT, "测试用例已更新，请重新领取任务");
        }
        return bundle;
    }
}
