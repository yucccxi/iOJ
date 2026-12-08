package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.config.ServerJudgeProperties;
import me.iynotuo.judge.submission.mapper.ExpiredLeaseRow;
import me.iynotuo.judge.submission.mapper.PendingSubmissionRow;
import me.iynotuo.judge.submission.mapper.SubmissionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PendingSubmissionRecoveryTest {

    @Mock
    private SubmissionMapper submissionMapper;

    @Mock
    private JudgeTaskRequeuer requeuer;

    private PendingSubmissionQueue queue;
    private PendingSubmissionRecovery recovery;

    @BeforeEach
    void setUp() {
        ServerJudgeProperties properties = new ServerJudgeProperties();
        properties.getDispatch().setMaxAttempts(3);
        properties.getDispatch().setRecoveryBatchSize(2);
        queue = new PendingSubmissionQueue();
        recovery = new PendingSubmissionRecovery(submissionMapper, requeuer, queue, properties);
    }

    @Test
    void requeuesExpiredClaimsAndRebuildsPendingQueue() {
        LocalDateTime now = LocalDateTime.now();
        when(submissionMapper.findExpiredLeasesAfter(any(LocalDateTime.class), eq(0L), eq(2)))
                .thenReturn(List.of(expired(1L, 1), expired(2L, 3)));
        when(submissionMapper.findExpiredLeasesAfter(any(LocalDateTime.class), eq(2L), eq(2)))
                .thenReturn(List.of());
        when(submissionMapper.findPendingIds(eq(0L), eq(2)))
                .thenReturn(List.of(pending(3L, 1), pending(4L, 3)));
        when(submissionMapper.findPendingIds(eq(4L), eq(2)))
                .thenReturn(List.of());
        when(requeuer.requeueOrFail(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(JudgeTaskRequeuer.Outcome.REQUEUED, JudgeTaskRequeuer.Outcome.FAILED);
        when(requeuer.failPendingOverAttempts(eq(4L), any(LocalDateTime.class))).thenReturn(true);

        recovery.recover();

        verify(requeuer).requeueOrFail(eq(1L), eq(1), any(LocalDateTime.class));
        verify(requeuer).requeueOrFail(eq(2L), eq(3), any(LocalDateTime.class));
        verify(requeuer).failPendingOverAttempts(eq(4L), any(LocalDateTime.class));
        assertThat(queue.pollFirst()).isEqualTo(3L);
        assertThat(queue.pollFirst()).isNull();
        assertThat(queue.isReady()).isTrue();
    }

    @Test
    void marksReadyWhenDatabaseIsEmpty() {
        when(submissionMapper.findExpiredLeasesAfter(any(LocalDateTime.class), anyLong(), anyInt()))
                .thenReturn(List.of());
        when(submissionMapper.findPendingIds(anyLong(), anyInt()))
                .thenReturn(List.of());

        recovery.recover();

        assertThat(queue.isReady()).isTrue();
        assertThat(queue.pollFirst()).isNull();
    }

    private ExpiredLeaseRow expired(long id, int attemptCount) {
        ExpiredLeaseRow row = new ExpiredLeaseRow();
        row.setId(id);
        row.setAttemptCount(attemptCount);
        return row;
    }

    private PendingSubmissionRow pending(long id, int attemptCount) {
        PendingSubmissionRow row = new PendingSubmissionRow();
        row.setId(id);
        row.setAttemptCount(attemptCount);
        return row;
    }
}
