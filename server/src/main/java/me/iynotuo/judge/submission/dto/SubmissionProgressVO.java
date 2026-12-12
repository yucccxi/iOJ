package me.iynotuo.judge.submission.dto;

import java.util.List;

/**
 * Batch response for the in-memory judging progress endpoint.
 */
public record SubmissionProgressVO(List<SubmissionProgressItemVO> items) {
}
