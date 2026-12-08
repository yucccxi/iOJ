package me.iynotuo.judge.judge.service;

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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JudgeLeaseReaperTest {

    @Mock
    private SubmissionMapper submissionMapper;

    @Mock
    private JudgeTaskRequeuer requeuer;

    private PendingSubmissionQueue pendingQueue;
    private JudgeLeaseReaper reaper;

    @BeforeEach
    void setUp() {
        pendingQueue = new PendingSubmissionQueue();
        pendingQueue.markReady();
        reaper = new JudgeLeaseReaper(submissionMapper, requeuer, pendingQueue);
    }

    @Test
    void requeuesExpiredLeasesWithRetryBudgetLeft() {
        when(submissionMapper.findExpiredLeases(any(LocalDateTime.class)))
                .thenReturn(List.of(expiredLease(1L, 1), expiredLease(2L, 3)));
        when(requeuer.requeueOrFail(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(JudgeTaskRequeuer.Outcome.REQUEUED, JudgeTaskRequeuer.Outcome.FAILED);

        reaper.reap();

        verify(requeuer).requeueOrFail(eq(1L), eq(1), any(LocalDateTime.class));
        verify(requeuer).requeueOrFail(eq(2L), eq(3), any(LocalDateTime.class));
    }

    @Test
    void doesNothingWhenNoLeaseHasExpired() {
        when(submissionMapper.findExpiredLeases(any(LocalDateTime.class))).thenReturn(List.of());

        reaper.reap();

        verify(requeuer, never()).requeueOrFail(anyLong(), anyInt(), any(LocalDateTime.class));
    }

    @Test
    void doesNothingBeforeStartupRecoveryIsReady() {
        pendingQueue = new PendingSubmissionQueue();
        reaper = new JudgeLeaseReaper(submissionMapper, requeuer, pendingQueue);

        reaper.reap();

        verify(submissionMapper, never()).findExpiredLeases(any(LocalDateTime.class));
    }

    private ExpiredLeaseRow expiredLease(long id, int attemptCount) {
        ExpiredLeaseRow row = new ExpiredLeaseRow();
        row.setId(id);
        row.setAttemptCount(attemptCount);
        return row;
    }
}
