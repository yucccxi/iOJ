package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.submission.mapper.ExpiredLeaseRow;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JudgeLeaseReaperTest {

    @Mock
    private SubmissionMapper submissionMapper;

    private JudgeLeaseReaper reaper;

    @BeforeEach
    void setUp() {
        ServerJudgeProperties properties = new ServerJudgeProperties();
        properties.getDispatch().setMaxAttempts(3);
        reaper = new JudgeLeaseReaper(submissionMapper, properties);
    }

    @Test
    void requeuesExpiredLeasesWithRetryBudgetLeft() {
        when(submissionMapper.findExpiredLeases(any(LocalDateTime.class)))
                .thenReturn(List.of(expiredLease(1L, 1), expiredLease(2L, 3)));
        when(submissionMapper.requeueExpiredLease(eq(1L), any(LocalDateTime.class), eq(3)))
                .thenReturn(1);
        when(submissionMapper.failExpiredLease(eq(2L), any(LocalDateTime.class), eq(3),
                contains("任务已终止"))).thenReturn(1);

        reaper.reap();

        verify(submissionMapper).requeueExpiredLease(eq(1L), any(LocalDateTime.class), eq(3));
        verify(submissionMapper).failExpiredLease(eq(2L), any(LocalDateTime.class), eq(3),
                contains("任务已终止"));
    }

    @Test
    void doesNothingWhenNoLeaseHasExpired() {
        when(submissionMapper.findExpiredLeases(any(LocalDateTime.class))).thenReturn(List.of());

        reaper.reap();

        verify(submissionMapper, never()).requeueExpiredLease(anyLong(), any(LocalDateTime.class), anyInt());
        verify(submissionMapper, never()).failExpiredLease(anyLong(), any(LocalDateTime.class), anyInt(),
                anyString());
    }

    private ExpiredLeaseRow expiredLease(long id, int attemptCount) {
        ExpiredLeaseRow row = new ExpiredLeaseRow();
        row.setId(id);
        row.setAttemptCount(attemptCount);
        return row;
    }
}
