package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.judge.ws.JudgeActiveTaskRegistry;
import me.iynotuo.judge.problem.entity.Problem;
import me.iynotuo.judge.problem.mapper.ProblemMapper;
import me.iynotuo.judge.protocol.JudgeLanguageConfig;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTestcaseRef;
import me.iynotuo.judge.protocol.ProblemType;
import me.iynotuo.judge.protocol.SubmissionStatus;
import me.iynotuo.judge.submission.entity.Submission;
import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.testcase.model.TestcaseBundle;
import me.iynotuo.judge.testcase.model.TestcaseRef;
import me.iynotuo.judge.testcase.repository.TestcaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Claim, release and task-construction operations for the WebSocket dispatcher.
 */
@Service
public class JudgeTaskService {

    private static final Logger log = LoggerFactory.getLogger(JudgeTaskService.class);

    private static final int CLAIM_MAX_ATTEMPTS = 3;
    public static final String TASK_UNAVAILABLE_MESSAGE = "题目或测试数据已不可用，无法判题";

    private final SubmissionMapper submissionMapper;
    private final ProblemMapper problemMapper;
    private final ServerJudgeProperties judgeProperties;
    private final TestcaseRepository testcaseRepository;
    private final PendingSubmissionQueue pendingQueue;
    private final JudgeTaskClaimer judgeTaskClaimer;
    private final JudgeActiveTaskRegistry activeTasks;
    private final ApplicationEventPublisher eventPublisher;

    public JudgeTaskService(SubmissionMapper submissionMapper,
                            ProblemMapper problemMapper,
                            ServerJudgeProperties judgeProperties,
                            TestcaseRepository testcaseRepository,
                            PendingSubmissionQueue pendingQueue,
                            JudgeTaskClaimer judgeTaskClaimer,
                            JudgeActiveTaskRegistry activeTasks,
                            ApplicationEventPublisher eventPublisher) {
        this.submissionMapper = submissionMapper;
        this.problemMapper = problemMapper;
        this.judgeProperties = judgeProperties;
        this.testcaseRepository = testcaseRepository;
        this.pendingQueue = pendingQueue;
        this.judgeTaskClaimer = judgeTaskClaimer;
        this.activeTasks = activeTasks;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Tries to claim one candidate for a specific node.
     *
     * @return the claimed task, or {@code null} when the candidate is stale or could not be claimed
     */
    public JudgeTaskClaimer.ClaimedTask claimOne(Long id, Long keyId, String nodeId) {
        for (int attempt = 1; attempt <= CLAIM_MAX_ATTEMPTS; attempt++) {
            try {
                return judgeTaskClaimer.claimOne(id, keyId, nodeId);
            } catch (PessimisticLockingFailureException ex) {
                log.warn("领取任务锁冲突 submissionId={} keyId={} nodeId={} attempt={}",
                        id, keyId, nodeId, attempt);
                if (attempt == CLAIM_MAX_ATTEMPTS) {
                    pendingQueue.add(id);
                    log.error("领取任务多次锁冲突，本轮放弃 submissionId={} keyId={} nodeId={}",
                            id, keyId, nodeId);
                    return null;
                }
                sleepQuietly(10L * attempt);
            } catch (RuntimeException ex) {
                log.error("领取任务异常 submissionId={} keyId={} nodeId={}", id, keyId, nodeId, ex);
                pendingQueue.add(id);
                return null;
            }
        }
        return null;
    }

    /**
     * Builds a task snapshot after the claim transaction has committed.
     *
     * @return the task, or {@code null} when the problem, language or test data no longer exists
     */
    public JudgeTask buildTask(JudgeTaskClaimer.ClaimedTask claimed) {
        Submission submission = claimed.submission();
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
        String interactorCode = problemMapper.findInteractorCode(problem.getId());
        ProblemType problemType = problem.getProblemType() == null
                ? ProblemType.STANDARD : problem.getProblemType();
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
                claimed.claimToken(),
                submission.getLanguage(),
                submission.getCode(),
                problem.getTimeLimitMs() == null ? 1000 : problem.getTimeLimitMs(),
                problem.getMemoryLimitMb() == null ? 256 : problem.getMemoryLimitMb(),
                languageConfig,
                problemType,
                checkerCode,
                interactorCode,
                testcaseRefs);
    }

    /**
     * Marks a claimed task as a system error when its data became unavailable during task build.
     */
    public void failClaim(Long submissionId, String claimToken, String message) {
        try {
            int updated = submissionMapper.failClaim(submissionId, claimToken, message, LocalDateTime.now());
            if (updated == 0) {
                log.warn("标记任务失败时 Claim 已失效 submissionId={}", submissionId);
            }
        } catch (RuntimeException ex) {
            log.warn("标记任务失败时出现异常 submissionId={}", submissionId, ex);
        }
    }

    /**
     * Returns an unstarted task to the queue when the agent cannot execute it or shuts down.
     */
    @Transactional
    public void release(Long submissionId, String claimToken) {
        if (claimToken == null || claimToken.isBlank()) {
            return;
        }
        if (submissionMapper.releaseClaim(submissionId, claimToken) > 0) {
            eventPublisher.publishEvent(new SubmissionPendingEvent(submissionId));
        }
    }

    /**
     * Returns one test case bundle for a live claim.
     *
     * <p>The in-memory lease is checked first, then the database claim is used as the durable
     * fencing check. The expected hash protects against test case replacement after dispatch.</p>
     */
    public TestcaseBundle testcaseBundle(Long submissionId, Long keyId, String claimToken,
                                         Long testcaseId, String expectedSha256) {
        if (claimToken == null || claimToken.isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "claimToken 不能为空");
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "sha256 不能为空");
        }
        if (!activeTasks.isActive(submissionId, keyId, claimToken)) {
            throw BusinessException.of(ErrorCode.CONFLICT, "判题任务已被重新领取或已失效");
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

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
