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
import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.testcase.TestcaseBundle;
import me.iynotuo.judge.testcase.TestcaseRef;
import me.iynotuo.judge.testcase.TestcaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Claim, heartbeat and release operations for remote judge agents.
 *
 * <p>Claims take their candidate ids from {@link PendingSubmissionQueue}. The database update is a
 * conditional CAS on {@code id + status = 'PENDING'}; no range {@code SELECT ... FOR UPDATE} is
 * used, so concurrent claims do not form the REPEATABLE READ gap-lock cycle that the old batch scan
 * could produce.</p>
 */
@Service
public class JudgeTaskService {

    private static final Logger log = LoggerFactory.getLogger(JudgeTaskService.class);

    private static final int CLAIM_MAX_ATTEMPTS = 3;
    private static final String TASK_UNAVAILABLE_MESSAGE = "题目或测试数据已不可用，无法判题";

    private final SubmissionMapper submissionMapper;
    private final ProblemMapper problemMapper;
    private final ServerJudgeProperties judgeProperties;
    private final JudgeKeyService judgeKeyService;
    private final JudgeNodeService judgeNodeService;
    private final TestcaseRepository testcaseRepository;
    private final PendingSubmissionQueue pendingQueue;
    private final JudgeTaskClaimer judgeTaskClaimer;
    private final ApplicationEventPublisher eventPublisher;

    public JudgeTaskService(SubmissionMapper submissionMapper,
                            ProblemMapper problemMapper,
                            ServerJudgeProperties judgeProperties,
                            JudgeKeyService judgeKeyService,
                            JudgeNodeService judgeNodeService,
                            TestcaseRepository testcaseRepository,
                            PendingSubmissionQueue pendingQueue,
                            JudgeTaskClaimer judgeTaskClaimer,
                            ApplicationEventPublisher eventPublisher) {
        this.submissionMapper = submissionMapper;
        this.problemMapper = problemMapper;
        this.judgeProperties = judgeProperties;
        this.judgeKeyService = judgeKeyService;
        this.judgeNodeService = judgeNodeService;
        this.testcaseRepository = testcaseRepository;
        this.pendingQueue = pendingQueue;
        this.judgeTaskClaimer = judgeTaskClaimer;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Claims up to {@code maxTasks} pending submissions for one agent.
     *
     * <p>Candidates come only from the in-memory queue. Each candidate is claimed in its own short
     * transaction, and task construction (including testcase manifest reads) happens after that
     * transaction commits, so a claim never holds submission row locks while doing file I/O.</p>
     */
    public List<JudgeTask> claim(Long keyId, JudgeTaskClaimRequest request) {
        if (request == null || request.nodeId() == null || request.nodeId().isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "nodeId 不能为空");
        }
        if (!pendingQueue.isReady()) {
            log.debug("待判题队列尚未就绪，暂不领取任务 keyId={}", keyId);
            return List.of();
        }

        List<Language> languages = request.languages();
        Set<Language> required = judgeProperties.getLanguages().keySet();
        Set<Language> supported = new HashSet<>(languages);
        if (!supported.containsAll(required)) {
            List<String> missing = required.stream()
                    .filter(language -> !supported.contains(language))
                    .map(Enum::name)
                    .sorted()
                    .toList();
            throw BusinessException.of(ErrorCode.CONFLICT,
                    "判题机缺少服务器要求的语言: " + String.join(",", missing));
        }

        String nodeId = request.nodeId().trim();
        judgeNodeService.ensureNode(nodeId, keyId, languages);

        int limit = Math.min(Math.max(1, request.maxTasks()),
                Math.max(1, judgeProperties.getDispatch().getMaxClaimBatch()));
        int leaseSeconds = Math.max(30, judgeProperties.getDispatch().getLeaseSeconds());
        List<JudgeTask> tasks = new ArrayList<>(limit);
        int candidatesTried = 0;
        int maxCandidates = Math.max(limit * 3, limit + 10);

        while (tasks.size() < limit && candidatesTried++ < maxCandidates) {
            Long id = pendingQueue.pollFirst();
            if (id == null) {
                break;
            }
            JudgeTaskClaimer.ClaimedTask claimed = claimOneWithRetry(id, keyId, nodeId, leaseSeconds);
            if (claimed == null) {
                continue;
            }
            JudgeTask task = buildTaskSafely(claimed, leaseSeconds);
            if (task != null) {
                tasks.add(task);
            }
        }

        if (!tasks.isEmpty()) {
            touchBestEffort(keyId);
            log.info("判题任务领取 keyId={} nodeId={} tasks={}", keyId, nodeId, tasks.size());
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
        if (submissionMapper.releaseClaim(submissionId, claimToken) > 0) {
            eventPublisher.publishEvent(new SubmissionPendingEvent(submissionId));
        }
    }

    private JudgeTaskClaimer.ClaimedTask claimOneWithRetry(Long id, Long keyId, String nodeId, int leaseSeconds) {
        for (int attempt = 1; attempt <= CLAIM_MAX_ATTEMPTS; attempt++) {
            try {
                return judgeTaskClaimer.claimOne(id, keyId, nodeId, leaseSeconds);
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

    private JudgeTask buildTaskSafely(JudgeTaskClaimer.ClaimedTask claimed, int leaseSeconds) {
        try {
            JudgeTask task = buildTask(claimed.submission(), claimed.claimToken(), leaseSeconds);
            if (task == null) {
                failClaimSafely(claimed.submission().getId(), claimed.claimToken(), TASK_UNAVAILABLE_MESSAGE);
            }
            return task;
        } catch (RuntimeException ex) {
            log.error("构建判题任务失败 submissionId={}", claimed.submission().getId(), ex);
            failClaimSafely(claimed.submission().getId(), claimed.claimToken(), TASK_UNAVAILABLE_MESSAGE);
            return null;
        }
    }

    private JudgeTask buildTask(Submission submission, String claimToken, int leaseSeconds) {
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

    private void failClaimSafely(Long submissionId, String claimToken, String message) {
        try {
            int updated = submissionMapper.failClaim(submissionId, claimToken, message, LocalDateTime.now());
            if (updated == 0) {
                log.warn("标记任务失败时 Claim 已失效 submissionId={}", submissionId);
            }
        } catch (RuntimeException ex) {
            log.warn("标记任务失败时出现异常 submissionId={}", submissionId, ex);
        }
    }

    private void touchBestEffort(Long keyId) {
        try {
            judgeKeyService.touch(keyId);
        } catch (RuntimeException ex) {
            log.warn("更新判题 key 最近使用时间失败 keyId={}", keyId, ex);
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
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
