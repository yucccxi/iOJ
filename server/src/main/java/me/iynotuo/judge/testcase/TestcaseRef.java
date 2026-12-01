package me.iynotuo.judge.testcase;

/** Per-test-case reference used when building a judge task. */
public record TestcaseRef(long id, int ordinal, String sha256, long size) {
}
