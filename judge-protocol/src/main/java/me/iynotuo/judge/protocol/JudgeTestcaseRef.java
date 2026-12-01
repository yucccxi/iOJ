package me.iynotuo.judge.protocol;

/**
 * Reference to one test case bundle delivered to a judge agent.
 *
 * <p>The content is a ZIP containing one {@code <random-key>.in} and one
 * {@code <random-key>.out} entry. The agent downloads it through the task-scoped testcase endpoint
 * and verifies {@code sha256} before using it.</p>
 *
 * @param id      stable test case id within the problem
 * @param ordinal test case number used in results, starting at 1
 * @param sha256  SHA-256 of the ZIP bundle
 * @param size    ZIP bundle size in bytes
 */
public record JudgeTestcaseRef(long id, int ordinal, String sha256, long size) {
}
