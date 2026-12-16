package me.iynotuo.judge.testcase.repository;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Configuration for the local testcase repository. */
@Getter
@Setter
@ConfigurationProperties(prefix = "ioj.testcase")
public class TestcaseRepositoryProperties {

    /**
     * Root directory for per-problem test case directories. Use an absolute path in production.
     */
    private String root = "./data/testcases";
}
