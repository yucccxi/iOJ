package me.iynotuo.judge.submission.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import me.iynotuo.judge.protocol.SubmissionStatus;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Progress of one submission held in server memory.
 */
public record SubmissionProgressItemVO(Long submissionId,
                                       SubmissionStatus status,
                                       int executedCases,
                                       @Schema(nullable = true) Integer totalCases,
                                       @Schema(nullable = true) Integer timeUsedMs,
                                       @Schema(nullable = true) Integer memoryUsedKb,
                                       List<SubmissionCaseVO> cases,
                                       @Schema(nullable = true) LocalDateTime updatedAt) {
}
