package me.iynotuo.judge.problem.service;

import me.iynotuo.judge.common.api.PageQuery;
import me.iynotuo.judge.common.api.PageResult;
import me.iynotuo.judge.common.enums.Difficulty;
import me.iynotuo.judge.common.enums.ProblemStatus;
import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ProblemProperties;
import me.iynotuo.judge.problem.dto.ProblemDetailVO;
import me.iynotuo.judge.problem.dto.ProblemSaveRequest;
import me.iynotuo.judge.problem.dto.ProblemSummaryVO;
import me.iynotuo.judge.problem.dto.SampleRequest;
import me.iynotuo.judge.problem.dto.SampleVO;
import me.iynotuo.judge.problem.dto.TagVO;
import me.iynotuo.judge.problem.entity.Problem;
import me.iynotuo.judge.problem.entity.ProblemSample;
import me.iynotuo.judge.problem.entity.ProblemScope;
import me.iynotuo.judge.problem.mapper.ProblemCriteria;
import me.iynotuo.judge.problem.mapper.ProblemMapper;
import me.iynotuo.judge.problem.mapper.ProblemSampleMapper;
import me.iynotuo.judge.problem.mapper.ProblemScopeMapper;
import me.iynotuo.judge.problem.mapper.ProblemSummaryRow;
import me.iynotuo.judge.problem.mapper.ProblemTagRow;
import me.iynotuo.judge.problem.mapper.TagMapper;
import me.iynotuo.judge.protocol.ProblemType;
import me.iynotuo.judge.security.LoginUser;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.testcase.repository.TestcaseRepository;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Problem business logic: draft creation, editing, status transitions, listing and review.
 *
 * <p>Only DRAFT problems can be edited or deleted; every other status must first be moved back
 * to DRAFT by the author (or an administrator through the admin status endpoint).</p>
 */
@Service
public class ProblemService {

    private static final Logger log = LoggerFactory.getLogger(ProblemService.class);

    private final ProblemMapper problemMapper;
    private final ProblemSampleMapper sampleMapper;
    private final TagMapper tagMapper;
    private final ProblemScopeMapper problemScopeMapper;
    private final UserMapper userMapper;
    private final SubmissionMapper submissionMapper;
    private final TestcaseRepository testcaseRepository;
    private final TransactionTemplate transactionTemplate;
    private final ProblemProperties properties;

    public ProblemService(ProblemMapper problemMapper,
                          ProblemSampleMapper sampleMapper,
                          TagMapper tagMapper,
                          ProblemScopeMapper problemScopeMapper,
                          UserMapper userMapper,
                          SubmissionMapper submissionMapper,
                          TestcaseRepository testcaseRepository,
                          PlatformTransactionManager transactionManager,
                          ProblemProperties properties) {
        this.problemMapper = problemMapper;
        this.sampleMapper = sampleMapper;
        this.tagMapper = tagMapper;
        this.problemScopeMapper = problemScopeMapper;
        this.userMapper = userMapper;
        this.submissionMapper = submissionMapper;
        this.testcaseRepository = testcaseRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.properties = properties;
    }

    @Transactional
    public ProblemDetailVO create(LoginUser current, ProblemSaveRequest request) {
        LocalDateTime now = LocalDateTime.now();
        Problem problem = new Problem();
        applyRequest(problem, request);
        problem.setAuthorId(current.id());
        // New problems always start as DRAFT; they can only be edited and submitted for
        // review/publishing from the draft state.
        problem.setStatus(ProblemStatus.DRAFT);
        problem.setSubmitCount(0);
        problem.setAcceptedCount(0);
        problem.setCreatedAt(now);
        problem.setUpdatedAt(now);
        problemMapper.insert(problem);
        replaceSamples(problem.getId(), request.samples());
        bindTags(problem.getId(), request.tagIds());
        return getDetail(problem.getId(), current);
    }

    @Transactional
    public ProblemDetailVO update(LoginUser current, Long id, ProblemSaveRequest request) {
        Problem problem = requireEditableForUpdate(current, id);
        ProblemType currentType = problem.getProblemType() == null
                ? ProblemType.STANDARD : problem.getProblemType();
        if (currentType != request.problemType()) {
            if (currentType == ProblemType.STANDARD
                    && StringUtils.hasText(problemMapper.findCheckerCode(id))) {
                throw BusinessException.of(ErrorCode.CONFLICT, "请先清空判题器代码再切换为交互题");
            }
            if (currentType == ProblemType.INTERACTIVE
                    && StringUtils.hasText(problemMapper.findInteractorCode(id))) {
                throw BusinessException.of(ErrorCode.CONFLICT, "请先清空交互器代码再切换为标准题");
            }
        }
        applyRequest(problem, request);
        problem.setUpdatedAt(LocalDateTime.now());
        problemMapper.update(problem);
        replaceSamples(id, request.samples());
        bindTags(id, request.tagIds());
        return getDetail(id, current);
    }

    /**
     * Deletes the problem and its submissions, then removes the on-disk test cases.
     *
     * <p>The database transaction is committed before the testcase lock is acquired. Holding a
     * repository write lock while waiting for submission-row locks could deadlock with a claim that
     * holds a submission row and wants to read the testcase manifest.</p>
     */
    public void delete(LoginUser current, Long id) {
        transactionTemplate.executeWithoutResult(status -> {
            requireEditableForUpdate(current, id);
            problemMapper.deleteById(id);
        });
        try {
            testcaseRepository.deleteProblem(id);
        } catch (RuntimeException ex) {
            log.warn("删除题目 {} 的测试用例目录失败，保留 orphan 目录: {}", id, ex.getMessage());
        }
    }

    /**
     * Problems uploaded by the current user, including drafts, pending review and published ones.
     */
    public PageResult<ProblemSummaryVO> pageMine(LoginUser current, String keyword, ProblemStatus status,
                                                 PageQuery query) {
        ProblemCriteria criteria = new ProblemCriteria();
        criteria.setKeyword(normalizeKeyword(keyword));
        criteria.setAuthorId(current.id());
        if (status != null) {
            criteria.setStatuses(List.of(status));
        }
        return queryPage(criteria, query);
    }

    /**
     * Administrator view: all problems, optionally filtered by status.
     */
    public PageResult<ProblemSummaryVO> pageForAdmin(String keyword, ProblemStatus status, PageQuery query) {
        ProblemCriteria criteria = new ProblemCriteria();
        criteria.setKeyword(normalizeKeyword(keyword));
        criteria.setStatuses(status == null ? null : List.of(status));
        return queryPage(criteria, query);
    }

    public ProblemDetailVO getDetail(Long id, LoginUser current) {
        Problem problem = requireProblem(id);
        if (!problem.getStatus().visibleToPublic() && cannotManage(current, problem)) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_PUBLISHED);
        }
        List<SampleVO> samples = sampleMapper.findByProblemId(id).stream().map(SampleVO::from).toList();
        List<TagVO> tags = tagMapper.findByProblemId(id).stream()
                .map(tag -> new TagVO(tag.getId(), tag.getName()))
                .toList();
        String authorNickname = Optional.ofNullable(userMapper.findById(problem.getAuthorId()))
                .map(User::getNickname)
                .orElse("已注销用户");
        boolean solved = current != null && submissionMapper.countAccepted(current.id(), id) > 0;
        return new ProblemDetailVO(problem.getId(), problem.getTitle(), problem.getDifficulty(),
                problem.getRating(), problem.getDescription(), problem.getInputFormat(), problem.getOutputFormat(),
                problem.getHint(), problem.getScopeId(), problem.getScopeName(),
                problem.getTimeLimitMs(), problem.getMemoryLimitMb(),
                problem.getStatus(), problem.getProblemType() == null ? ProblemType.STANDARD : problem.getProblemType(),
                problem.getAuthorId(), authorNickname, tags, samples,
                problem.getSubmitCount(), problem.getAcceptedCount(), solved,
                problem.getCreatedAt(), problem.getUpdatedAt(), problem.isHasChecker(), problem.isHasInteractor());
    }

    /**
     * Administrator status control: any remaining status can be set from any state. Publishing
     * still requires at least one test case.
     */
    @Transactional
    public void updateStatus(Long id, ProblemStatus status) {
        if (status == null) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "状态不能为空");
        }
        Problem problem = requireProblemForUpdate(id);
        if (status == ProblemStatus.PUBLISHED) {
            validatePublishable(problem);
        }
        problemMapper.updateStatus(id, status, LocalDateTime.now());
    }

    /**
     * Author status action: move any owned problem back to DRAFT, or submit a DRAFT with at least
     * one test case for review. Submitting follows the current auto-publish setting uniformly,
     * including for administrators acting as authors.
     */
    @Transactional
    public ProblemDetailVO updateStatusByAuthor(LoginUser current, Long id, ProblemStatus status) {
        Problem problem = requireProblemForUpdate(id);
        if (current == null || !current.isSelf(problem.getAuthorId())) {
            throw BusinessException.of(ErrorCode.FORBIDDEN, "只有题目作者可以提交审核或转为草稿");
        }
        if (status == ProblemStatus.DRAFT) {
            problemMapper.updateStatus(id, ProblemStatus.DRAFT, LocalDateTime.now());
        } else if (status == ProblemStatus.PENDING_REVIEW) {
            if (problem.getStatus() != ProblemStatus.DRAFT) {
                throw BusinessException.of(ErrorCode.PROBLEM_NOT_DRAFT, "只有草稿状态的题目可以提交审核");
            }
            validatePublishable(problem);
            ProblemStatus target = properties.isAutoPublish()
                    ? ProblemStatus.PUBLISHED : ProblemStatus.PENDING_REVIEW;
            problemMapper.updateStatus(id, target, LocalDateTime.now());
        } else {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "作者只能提交审核或转为草稿");
        }
        return getDetail(id, current);
    }

    /**
     * Returns whether a problem row still exists. Used by the testcase service after a file write to
     * detect a concurrent problem deletion.
     */
    public boolean exists(Long problemId) {
        return problemMapper.findById(problemId) != null;
    }

    /**
     * Reused by the test case service: rejects callers who may not manage this problem.
     */
    public void assertManageable(LoginUser current, Long problemId) {
        assertCanManage(current, requireProblem(problemId));
    }

    /**
     * Reused by write endpoints: the caller must manage the problem and it must be a DRAFT.
     */
    public void assertEditable(LoginUser current, Long problemId) {
        requireEditable(current, problemId);
    }

    /**
     * Replaces or clears the custom checker (special judge) of a problem.
     *
     * <p>Kept out of {@link #update} on purpose: that endpoint replaces the whole problem, so a
     * client that forgot to send the checker back would silently restore the built-in comparator and
     * change how every future submission is judged.</p>
     *
     * @param current the authenticated user; must be the author or an administrator
     * @param id      problem id
     * @param code    checker source, or {@code null}/blank to fall back to {@code OutputComparator}
     */
    @Transactional
    public void updateChecker(LoginUser current, Long id, String code) {
        Problem problem = requireEditableForUpdate(current, id);
        String normalized = StringUtils.hasText(code) ? code : null;
        if (normalized != null && problem.getProblemType() != ProblemType.STANDARD) {
            throw BusinessException.of(ErrorCode.CONFLICT, "交互题不能配置自定义判题器");
        }
        problemMapper.updateChecker(id, normalized, LocalDateTime.now());
    }

    /**
     * Reads the custom checker source of a problem.
     *
     * @param current the authenticated user; must be the author or an administrator
     * @param id      problem id
     * @return the checker source, or an empty string when the problem uses the built-in comparator
     */
    public String getChecker(LoginUser current, Long id) {
        Problem problem = requireProblem(id);
        assertCanManage(current, problem);
        String code = problemMapper.findCheckerCode(id);
        return code == null ? "" : code;
    }

    /**
     * Replaces or clears the interactor source of an interactive problem.
     *
     * <p>Stored outside the full problem replacement endpoint for the same reason as the checker:
     * forgetting to send the source must never silently erase it. Clearing is allowed for either
     * problem type; uploading non-empty source requires an interactive problem.</p>
     *
     * @param current the authenticated user; must be the author or an administrator
     * @param id      problem id
     * @param code    interactor source, or {@code null}/blank to clear it
     */
    @Transactional
    public void updateInteractor(LoginUser current, Long id, String code) {
        Problem problem = requireEditableForUpdate(current, id);
        String normalized = StringUtils.hasText(code) ? code : null;
        if (normalized != null && problem.getProblemType() != ProblemType.INTERACTIVE) {
            throw BusinessException.of(ErrorCode.CONFLICT, "标准题不能配置交互器");
        }
        problemMapper.updateInteractor(id, normalized, LocalDateTime.now());
    }

    /**
     * Reads the interactor source of a problem.
     *
     * @param current the authenticated user; must be the author or an administrator
     * @param id      problem id
     * @return the interactor source, or an empty string when none is configured
     */
    public String getInteractor(LoginUser current, Long id) {
        Problem problem = requireProblem(id);
        assertCanManage(current, problem);
        String code = problemMapper.findInteractorCode(id);
        return code == null ? "" : code;
    }

    private void applyRequest(Problem problem, ProblemSaveRequest request) {
        if (request.difficulty() == Difficulty.UNKNOWN) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "本地题目难度只能是 EASY、MEDIUM 或 HARD");
        }
        problem.setTitle(request.title().trim());
        problem.setDifficulty(request.difficulty());
        problem.setProblemType(request.problemType());
        // Rating is an independent, optional numeric difficulty used for filtering; it is not
        // derived from difficulty, so a client that never sends it simply leaves it null.
        problem.setRating(request.rating());
        problem.setDescription(request.description());
        problem.setInputFormat(request.inputFormat());
        problem.setOutputFormat(request.outputFormat());
        problem.setHint(request.hint());
        // Local problems do not choose a scope: the reserved LOCAL row is assigned automatically
        // on both create and update, so the client cannot move a problem to an external scope.
        problem.setScopeId(localScopeId());
        problem.setTimeLimitMs(request.timeLimitMs() == null ? 1000 : request.timeLimitMs());
        problem.setMemoryLimitMb(request.memoryLimitMb() == null ? 256 : request.memoryLimitMb());
    }

    private void replaceSamples(Long problemId, List<SampleRequest> samples) {
        sampleMapper.deleteByProblemId(problemId);
        if (samples == null || samples.isEmpty()) {
            return;
        }
        List<ProblemSample> entities = new ArrayList<>(samples.size());
        for (int i = 0; i < samples.size(); i++) {
            SampleRequest sample = samples.get(i);
            ProblemSample entity = new ProblemSample();
            entity.setProblemId(problemId);
            entity.setOrdinal(i + 1);
            entity.setInputData(sample.input());
            entity.setOutputData(sample.output());
            entity.setExplanation(sample.explanation());
            entities.add(entity);
        }
        sampleMapper.insertBatch(entities);
    }

    /**
     * Replaces the tag links of a problem.
     *
     * <p>Tags are a shared, administrator-managed dictionary, so ids that do not exist are rejected
     * instead of being created implicitly. Duplicate ids are ignored.</p>
     */
    private void bindTags(Long problemId, List<Long> tagIds) {
        tagMapper.deleteProblemTags(problemId);
        if (tagIds == null || tagIds.isEmpty()) {
            return;
        }
        List<Long> ids = tagIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return;
        }
        if (tagMapper.findByIds(ids).size() != ids.size()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "标签不存在");
        }
        tagMapper.insertProblemTags(problemId, ids);
    }

    private PageResult<ProblemSummaryVO> queryPage(ProblemCriteria criteria, PageQuery query) {
        long total = problemMapper.countPage(criteria);
        if (total == 0) {
            return PageResult.empty(query);
        }
        criteria.setOffset(query.offset());
        criteria.setLimit(query.size());
        List<ProblemSummaryRow> rows = problemMapper.findPage(criteria);
        if (rows.isEmpty()) {
            return PageResult.of(List.of(), total, query);
        }
        List<Long> problemIds = rows.stream().map(ProblemSummaryRow::getId).toList();
        Map<Long, List<TagVO>> tagsByProblem = tagMapper.findByProblemIds(problemIds).stream()
                .collect(Collectors.groupingBy(ProblemTagRow::getProblemId,
                        Collectors.mapping(row -> new TagVO(row.getId(), row.getName()), Collectors.toList())));
        List<ProblemSummaryVO> items = rows.stream()
                .map(row -> new ProblemSummaryVO(row.getId(), row.getTitle(), row.getDifficulty(), row.getRating(),
                        row.getStatus(), row.getSubmitCount(), row.getAcceptedCount(), row.getAuthorId(),
                        row.getAuthorNickname(), tagsByProblem.getOrDefault(row.getId(), List.of()),
                        row.getCreatedAt()))
                .toList();
        return PageResult.of(items, total, query);
    }

    private boolean cannotManage(LoginUser current, Problem problem) {
        if (current == null) {
            return true;
        }
        return !current.isAdmin() && !current.isSelf(problem.getAuthorId());
    }

    private void assertCanManage(LoginUser current, Problem problem) {
        if (cannotManage(current, problem)) {
            throw BusinessException.of(ErrorCode.FORBIDDEN, "只有题目作者或管理员可以操作该题目");
        }
    }

    private Problem requireProblem(Long id) {
        Problem problem = problemMapper.findById(id);
        if (problem == null) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        return problem;
    }

    private Problem requireEditable(LoginUser current, Long id) {
        Problem problem = requireProblem(id);
        assertCanManage(current, problem);
        if (problem.getStatus() != ProblemStatus.DRAFT) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_DRAFT);
        }
        return problem;
    }

    private Problem requireProblemForUpdate(Long id) {
        Problem problem = problemMapper.findByIdForUpdate(id);
        if (problem == null) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
        }
        return problem;
    }

    private Problem requireEditableForUpdate(LoginUser current, Long id) {
        Problem problem = requireProblemForUpdate(id);
        assertCanManage(current, problem);
        if (problem.getStatus() != ProblemStatus.DRAFT) {
            throw BusinessException.of(ErrorCode.PROBLEM_NOT_DRAFT);
        }
        return problem;
    }

    /**
     * Validates the publication prerequisites shared by author submission and administrator publish.
     * Must be called while holding the problem row lock.
     */
    private void validatePublishable(Problem problem) {
        if (testcaseRepository.count(problem.getId()) == 0) {
            throw BusinessException.of(ErrorCode.PROBLEM_NO_TESTCASE);
        }
        if (problem.getProblemType() == ProblemType.INTERACTIVE
                && !StringUtils.hasText(problemMapper.findInteractorCode(problem.getId()))) {
            throw BusinessException.of(ErrorCode.PROBLEM_INTERACTOR_REQUIRED);
        }
    }

    private String normalizeKeyword(String keyword) {
        return StringUtils.hasText(keyword) ? keyword.trim() : null;
    }

    /**
     * Resolves the reserved LOCAL scope. It is inserted by schema.sql/seed.sql; if it is missing the
     * database was initialised with an old script, which is a deployment error rather than a client
     * error.
     */
    private Long localScopeId() {
        ProblemScope local = problemScopeMapper.findByName(ProblemScope.LOCAL);
        if (local == null) {
            throw BusinessException.of(ErrorCode.INTERNAL_ERROR,
                    "数据库缺少系统保留 scope LOCAL，请执行 db/seed.sql");
        }
        return local.getId();
    }
}
