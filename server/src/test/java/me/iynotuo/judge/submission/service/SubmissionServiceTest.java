package me.iynotuo.judge.submission.service;

import me.iynotuo.judge.common.enums.ProblemStatus;
import me.iynotuo.judge.common.enums.UserRole;
import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.config.SubmissionProperties;
import me.iynotuo.judge.problem.entity.Problem;
import me.iynotuo.judge.problem.mapper.ProblemMapper;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.SubmissionStatus;
import me.iynotuo.judge.security.LoginUser;
import me.iynotuo.judge.testcase.TestcaseRepository;
import me.iynotuo.judge.submission.dto.SubmitRequest;
import me.iynotuo.judge.submission.entity.Submission;
import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import me.iynotuo.judge.submission.mapper.SubmissionCaseMapper;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SubmissionServiceTest {

    @Mock
    private SubmissionMapper submissionMapper;

    @Mock
    private SubmissionCaseMapper submissionCaseMapper;

    @Mock
    private ProblemMapper problemMapper;

    @Mock
    private TestcaseRepository testcaseRepository;

    @Mock
    private UserMapper userMapper;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private SubmissionService service;
    private LoginUser user;
    private SubmitRequest request;
    private Problem problem;

    @BeforeEach
    void setUp() {
        ServerJudgeProperties judgeProperties = new ServerJudgeProperties();
        judgeProperties.getLanguages().put(Language.JAVA, new ServerJudgeProperties.LanguageConfig());
        service = new SubmissionService(submissionMapper, submissionCaseMapper, problemMapper,
                testcaseRepository, userMapper, judgeProperties, new SubmissionProperties(), eventPublisher);

        user = new LoginUser(7L, "alice", "Alice", UserRole.USER);
        request = new SubmitRequest(1L, Language.JAVA, "code");

        problem = new Problem();
        problem.setId(1L);
        problem.setAuthorId(99L);
        problem.setStatus(ProblemStatus.PUBLISHED);
        problem.setTitle("A+B");
        problem.setSubmitCount(0);
    }

    @Test
    void incrementsSubmitCountBeforeInsertingSubmission() {
        when(problemMapper.findById(1L)).thenReturn(problem);
        when(testcaseRepository.count(1L)).thenReturn(1);
        when(problemMapper.increaseSubmitCount(1L)).thenReturn(1);
        when(submissionMapper.insert(any(Submission.class))).thenAnswer(invocation -> {
            Submission submission = invocation.getArgument(0);
            submission.setId(2L);
            return 1;
        });
        when(submissionMapper.findById(2L)).thenReturn(storedSubmission());
        when(submissionCaseMapper.findBySubmissionId(2L)).thenReturn(List.of());
        User author = new User();
        author.setId(7L);
        author.setNickname("Alice");
        when(userMapper.findById(7L)).thenReturn(author);

        service.submit(user, request);

        InOrder order = inOrder(problemMapper, submissionMapper, eventPublisher);
        order.verify(problemMapper).increaseSubmitCount(1L);
        order.verify(submissionMapper).insert(any(Submission.class));
        order.verify(eventPublisher).publishEvent(new SubmissionPendingEvent(2L));
    }

    @Test
    void doesNotInsertSubmissionWhenProblemDisappears() {
        when(problemMapper.findById(1L)).thenReturn(problem);
        when(testcaseRepository.count(1L)).thenReturn(1);
        when(problemMapper.increaseSubmitCount(1L)).thenReturn(0);

        assertThatThrownBy(() -> service.submit(user, request))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.PROBLEM_NOT_FOUND));

        verify(submissionMapper, never()).insert(any(Submission.class));
    }

    private Submission storedSubmission() {
        Submission submission = new Submission();
        submission.setId(2L);
        submission.setProblemId(1L);
        submission.setUserId(7L);
        submission.setLanguage(Language.JAVA);
        submission.setCode("code");
        submission.setStatus(SubmissionStatus.PENDING);
        submission.setCreatedAt(LocalDateTime.now());
        return submission;
    }
}
