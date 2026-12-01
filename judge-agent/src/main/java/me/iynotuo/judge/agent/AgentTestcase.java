package me.iynotuo.judge.agent;

/** One test case downloaded and parsed from its ZIP bundle. */
public record AgentTestcase(long id, int ordinal, String input, String output, String sha256) {
}
