package me.iynotuo.judge.testcase.model;

import java.time.LocalDateTime;

/** Test case metadata returned by the repository. */
public record TestcaseInfo(long id, int ordinal, int inputBytes, int outputBytes, LocalDateTime createdAt) {
}
