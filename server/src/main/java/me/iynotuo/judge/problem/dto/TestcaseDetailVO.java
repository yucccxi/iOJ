package me.iynotuo.judge.problem.dto;

/**
 * Full test case content returned to the problem author or an administrator.
 */
public record TestcaseDetailVO(String id, Integer ordinal, String input, String output) {
}
