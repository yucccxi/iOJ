package me.iynotuo.judge.submission.entity;

import lombok.Data;
import me.iynotuo.judge.protocol.SubmissionStatus;

/**
 * The result of one test case within a submission.
 */
@Data
public class SubmissionCase {

    private Long id;

    private Long submissionId;

    private Integer caseOrdinal;

    private SubmissionStatus status;

    private Integer timeUsedMs;

    private Integer memoryUsedKb;

    /**
     * Result message for this test case. The built-in comparator may include the first mismatching
     * expected token; custom checkers must not expose hidden test data.
     */
    private String message;
}
