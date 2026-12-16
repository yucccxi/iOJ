package me.iynotuo.judge.testcase.bundle;

import java.nio.file.Path;

/**
 * One fully written test case bundle waiting in a staging directory to be committed by the
 * repository.
 */
public record StagedTestcase(Path path,
                             String bundle,
                             String sha256,
                             long bundleSize,
                             int inputBytes,
                             int outputBytes) {
}
