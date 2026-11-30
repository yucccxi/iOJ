package me.iynotuo.judge.submission.mapper;

import lombok.Data;

/**
 * Minimal projection of a submission whose judge lease has expired.
 */
@Data
public class ExpiredLeaseRow {

    private Long id;

    private Integer attemptCount;
}
