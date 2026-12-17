package me.iynotuo.judge.submission.service;

import me.iynotuo.judge.common.api.PageQuery;
import me.iynotuo.judge.common.api.PageResult;
import me.iynotuo.judge.protocol.SubmissionStatus;
import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.config.SubmissionProperties;
import me.iynotuo.judge.problem.entity.Problem;
import me.iynotuo.judge.problem.mapper.ProblemMapper;
import me.iynotuo.judge.security.LoginUser;
import me.iynotuo.judge.testcase.repository.TestcaseRepository;
import me.iynotuo.judge.submission.dto.SubmissionCaseVO;
import me.iynotuo.judge.submission.dto.SubmissionDetailVO;
import me.iynotuo.judge.submission.dto.SubmissionSummaryVO;
import me.iynotuo.judge.submission.dto.SubmitRequest;
import me.iynotuo.judge.submission.entity.Submission;
import me.iynotuo.judge.submission.entity.SubmissionCase;
import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import me.iynotuo.judge.submission.mapper.SubmissionCaseMapper;
import me.iynotuo.judge.submission.mapper.SubmissionCriteria;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.submission.mapper.SubmissionSummaryRow;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Code submission and submission history.
 */
@Service
public class SubmissionService {

    private final SubmissionMapper submissionMapper;
    private final SubmissionCaseMapper submissionCaseMapper;
    private final ProblemMapper problemMapper;
    private final TestcaseRepository testcaseRepository;
    private final UserMapper userMapper;
    private final ServerJudgeProperties judgeProperties;
    private final SubmissionProperties submissionProperties;
    private final SubmissionRateLimiter submissionRateLimiter;
    private final ApplicationEventPublisher eventPublisher;

    public SubmissionService(SubmissionMapper submissionMapper,
                             SubmissionCaseMapper submissionCaseMapper,
                             ProblemMapper problemMapper,
                             TestcaseRepository testcaseRepository,
                             UserMapper userMapper,
                             ServerJudgeProperties judgeProperties,
                             SubmissionProperties submissionProperties,
                             SubmissionRateLimiter submissionRateLimiter,
                             ApplicationEventPublisher eventPublisher) {
        this.submissionMapper = submissionMapper;
        this.submissionCaseMapper = submissionCaseMapper;
        this.problemMapper = problemMapper;
        this.testcaseRepository = testcaseRepository;
        this.userMapper = userMapper;
        this.judgeProperties = judgeProperties;
        this.submissionProperties = submissionProperties;
        this.submissionRateLimiter = submissionRateLimiter;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Submits code. The row is stored as PENDING and picked up asynchronously by a remote judge agent.
     */
    @Transactional
    public SubmissionDetailVO submit(LoginUser current, SubmitRequest request) {
        Problem problem = problemMapper.findById(request.problemId());
        if (problem == null) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        boolean manager = current.isAdmin() || current.isSelf(problem.getAuthorId());
        if (!problem.getStatus().visibleToPublic() && !manager) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_PUBLISHED);
        }
        if (!judgeProperties.getLanguages().containsKey(request.language())) {
            throw BusinessException.of(ErrorCode.UNSUPPORTED_LANGUAGE);
        }

        if (request.code().length() > submissionProperties.getMaxCodeLength()) {
            throw BusinessException.of(ErrorCode.CODE_TOO_LONG,
                    "代码长度不能超过 " + submissionProperties.getMaxCodeLength() + " 字符");
        }
        if (testcaseRepository.count(problem.getId()) == 0) {
            throw BusinessException.of(ErrorCode.PROBLEM_NO_TESTCASE);
        }
        // Only validation-passed submissions count toward the per-user minimum interval. The
        // limiter is in-memory and does not participate in the database transaction.
        submissionRateLimiter.checkAndRecord(current);

        Submission submission = new Submission();
        submission.setProblemId(problem.getId());
        submission.setUserId(current.id());
        submission.setLanguage(request.language());
        submission.setCode(request.code());
        submission.setStatus(SubmissionStatus.PENDING);
        submission.setCreatedAt(LocalDateTime.now());
        // Update the parent problem first when the problem is still published. The insert below
        // takes a shared lock on problems for foreign-key validation; updating the same row
        // afterwards would upgrade that lock and can deadlock when two submissions for one
        // problem run concurrently. Draft/pending submissions do not count toward stats.
        if (problem.getStatus().visibleToPublic()) {
            if (problemMapper.increaseSubmitCountIfPublished(problem.getId()) == 0
                    && problemMapper.findById(problem.getId()) == null) {
                throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
            }
        } else if (problemMapper.findById(problem.getId()) == null) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        submissionMapper.insert(submission);
        // The listener runs in the BEFORE_COMMIT phase. This must not be moved after commit: the
        // claim queue is the only candidate source and there is no periodic reconciliation.
        eventPublisher.publishEvent(new SubmissionPendingEvent(submission.getId()));
        return getDetail(submission.getId());
    }

    /**
     * Submission detail. Fully public: source code, compiler output, judge message and per-case results are returned to every caller, including anonymous readers.
     */
    public SubmissionDetailVO getDetail(Long id) {
        Submission submission = requireSubmission(id);
        Problem problem = problemMapper.findById(submission.getProblemId());
        List<SubmissionCaseVO> cases = submissionCaseMapper.findBySubmissionId(id).stream()
                .map(this::toCaseVO)
                .toList();
        String problemTitle = problem == null ? "已删除的题目" : problem.getTitle();
        String userNickname = Optional.ofNullable(userMapper.findById(submission.getUserId()))
                .map(User::getNickname)
                .orElse("已注销用户");
        return new SubmissionDetailVO(submission.getId(), submission.getProblemId(), problemTitle,
                submission.getUserId(), userNickname, submission.getLanguage(),
                submission.getCode(), submission.getStatus(),
                submission.getTimeUsedMs(), submission.getMemoryUsedKb(),
                submission.getCompileMessage(), submission.getJudgeMessage(),
                submission.getCreatedAt(), submission.getJudgedAt(), cases);
    }

    /**
     * Public submission list; source code is never included.
     */
    public PageResult<SubmissionSummaryVO> page(Long problemId, Long userId, SubmissionStatus status,
                                                PageQuery query) {
        SubmissionCriteria criteria = new SubmissionCriteria();
        criteria.setProblemId(problemId);
        criteria.setUserId(userId);
        criteria.setStatus(status);

        long total = submissionMapper.countPage(criteria);
        if (total == 0) {
            return PageResult.empty(query);
        }
        criteria.setOffset(query.offset());
        criteria.setLimit(query.size());
        List<SubmissionSummaryRow> rows = submissionMapper.findPage(criteria);
        List<SubmissionSummaryVO> items = rows.stream()
                .map(row -> new SubmissionSummaryVO(row.getId(), row.getProblemId(), row.getProblemTitle(),
                        row.getUserId(), row.getUserNickname(), row.getLanguage(), row.getStatus(),
                        row.getTimeUsedMs(), row.getMemoryUsedKb(),
                        row.getCreatedAt()))
                .toList();
        return PageResult.of(items, total, query);
    }

    private SubmissionCaseVO toCaseVO(SubmissionCase item) {
        return new SubmissionCaseVO(item.getCaseOrdinal(), item.getStatus(),
                item.getTimeUsedMs(), item.getMemoryUsedKb(), item.getMessage());
    }

    private Submission requireSubmission(Long id) {
        Submission submission = submissionMapper.findById(id);
        if (submission == null) {
            throw BusinessException.of(ErrorCode.SUBMISSION_NOT_FOUND);
        }
        return submission;
    }
}
