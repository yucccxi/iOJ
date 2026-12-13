package me.iynotuo.judge.submission.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.SubmissionStatus;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Submission detail. Fully public: code, compileMessage, judgeMessage and cases are returned to
 * every caller. {@code code} stays nullable for a future per-user privacy setting.
 */
public record SubmissionDetailVO(Long id, Long problemId, String problemTitle, Long userId, String userNickname,
                                 Language language, @Schema(nullable = true) String code,
                                 SubmissionStatus status,
                                 @Schema(nullable = true) Integer timeUsedMs,
                                 @Schema(nullable = true) Integer memoryUsedKb,
                                 @Schema(nullable = true) String compileMessage,
                                 @Schema(nullable = true) String judgeMessage,
                                 LocalDateTime createdAt, @Schema(nullable = true) LocalDateTime judgedAt,
                                 List<SubmissionCaseVO> cases) {
}
