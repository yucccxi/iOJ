package me.iynotuo.judge.submission.mapper;

import lombok.Data;

/**
 * Minimal projection of a JUDGING submission used by startup recovery.
 */
@Data
public class JudgingSubmissionRow {

    private Long id;

    private String claimToken;

    private Integer attemptCount;
}
