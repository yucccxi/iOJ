package me.iynotuo.judge.agent;

/** Raised when a test case changed between task claim and download. */
public class TestcaseChangedException extends Exception {

    public TestcaseChangedException(String message) {
        super(message);
    }
}
