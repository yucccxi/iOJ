package me.iynotuo.judge.testcase.repository;

/** Base exception for testcase storage failures. */
public class TestcaseRepositoryException extends RuntimeException {

    public TestcaseRepositoryException(String message) {
        super(message);
    }

    public TestcaseRepositoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
