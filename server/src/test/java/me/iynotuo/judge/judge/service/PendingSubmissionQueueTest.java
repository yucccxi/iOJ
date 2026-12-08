package me.iynotuo.judge.judge.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PendingSubmissionQueueTest {

    @Test
    void returnsIdsInOrderAndIgnoresDuplicates() {
        PendingSubmissionQueue queue = new PendingSubmissionQueue();

        queue.add(30L);
        queue.add(10L);
        queue.add(20L);
        queue.add(10L);
        queue.addAll(List.of(20L, 40L));

        assertThat(queue.pollFirst()).isEqualTo(10L);
        assertThat(queue.pollFirst()).isEqualTo(20L);
        assertThat(queue.pollFirst()).isEqualTo(30L);
        assertThat(queue.pollFirst()).isEqualTo(40L);
        assertThat(queue.pollFirst()).isNull();
    }

    @Test
    void concurrentConsumersNeverReceiveTheSameId() throws Exception {
        PendingSubmissionQueue queue = new PendingSubmissionQueue();
        int count = 2_000;
        for (long id = 1; id <= count; id++) {
            queue.add(id);
        }

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(8);
        java.util.concurrent.ConcurrentHashMap<Long, Boolean> seen = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicInteger duplicates = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger claimed = new java.util.concurrent.atomic.AtomicInteger();

        try {
            for (int i = 0; i < 8; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        Long id;
                        while ((id = queue.pollFirst()) != null) {
                            if (seen.putIfAbsent(id, Boolean.TRUE) != null) {
                                duplicates.incrementAndGet();
                            } else {
                                claimed.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(claimed.get()).isEqualTo(count);
        assertThat(duplicates.get()).isZero();
        assertThat(queue.size()).isZero();
    }

    @Test
    void startsNotReadyAndBecomesReadyOnlyWhenMarked() {
        PendingSubmissionQueue queue = new PendingSubmissionQueue();

        assertThat(queue.isReady()).isFalse();
        queue.markReady();
        assertThat(queue.isReady()).isTrue();
    }
}
