package me.iynotuo.judge.judge.ws;

import me.iynotuo.judge.config.ServerJudgeProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Drops finished progress entries once their short retention window has passed.
 */
@Component
public class JudgeProgressCleanup {

    private final JudgeCompletedProgressCache completed;
    private final ServerJudgeProperties properties;

    public JudgeProgressCleanup(JudgeCompletedProgressCache completed,
                                ServerJudgeProperties properties) {
        this.completed = completed;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${ioj.judge.dispatch.progress-cleanup-interval-ms:10000}")
    public void cleanup() {
        long retentionMs = Math.max(0, properties.getDispatch().getCompletedProgressRetentionMs());
        LocalDateTime cutoff = LocalDateTime.now().minusNanos(retentionMs * 1_000_000L);
        completed.removeCompletedBefore(cutoff);
    }
}
