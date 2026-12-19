package me.iynotuo.judge.problem.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import me.iynotuo.judge.common.enums.Difficulty;
import me.iynotuo.judge.common.enums.ProblemStatus;
import me.iynotuo.judge.protocol.ProblemType;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Problem detail. solved tells whether the current user has already passed it (always false for anonymous callers).
 *
 * <p>hasChecker only reports whether a custom checker exists; the checker source itself is never
 * part of this response.</p>
 *
 * <p>rating is the numeric difficulty (0-5000) used for filtering; an unrated problem is
 * exposed as {@code -1} rather than {@code null}. difficulty remains the coarse label and is not
 * derived from rating.</p>
 */
public record ProblemDetailVO(Long id, String title, Difficulty difficulty, Integer rating, String description,
                              @Schema(nullable = true) String inputFormat,
                              @Schema(nullable = true) String outputFormat,
                              @Schema(nullable = true) String hint,
                              Long scopeId,
                              String scopeName,
                              int timeLimitMs, int memoryLimitMb,
                              ProblemStatus status, ProblemType problemType,
                              Long authorId, String authorNickname, List<TagVO> tags,
                              List<SampleVO> samples, long submitCount, long acceptedCount, boolean solved,
                              LocalDateTime createdAt, LocalDateTime updatedAt,
                              boolean hasChecker, boolean hasInteractor) {

    public ProblemDetailVO {
        rating = rating == null ? -1 : rating;
    }
}
