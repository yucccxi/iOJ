package me.iynotuo.judge.submission.mapper;

import lombok.Data;

/**
 * Minimal projection of a PENDING submission used by startup recovery.
 */
@Data
public class PendingSubmissionRow {

    private Long id;

    private Integer attemptCount;
}
