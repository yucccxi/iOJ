package me.iynotuo.judge.testcase.repository;

import me.iynotuo.judge.testcase.bundle.StagedTestcase;
import me.iynotuo.judge.testcase.bundle.StagedTestcaseWriter;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Temporary directory holding the bundles of one ZIP import before they are committed.
 *
 * <p>Nothing in here is referenced by the problem's manifest until the repository commits the
 * staging object. Closing the staging object always removes whatever was not moved to the final
 * problem directory.</p>
 */
public final class TestcaseStaging implements Closeable {

    private final long problemId;
    private final Path directory;
    private final List<StagedTestcase> testcases = new ArrayList<>();

    TestcaseStaging(long problemId, Path directory) {
        this.problemId = problemId;
        this.directory = directory;
    }

    public long problemId() {
        return problemId;
    }

    public StagedTestcaseWriter newCaseWriter(int maxFieldBytes) {
        return new StagedTestcaseWriter(directory, maxFieldBytes);
    }

    public void register(StagedTestcase testcase) {
        testcases.add(testcase);
    }

    public List<StagedTestcase> testcases() {
        return List.copyOf(testcases);
    }

    @Override
    public void close() {
        deleteRecursivelyQuietly(directory);
    }

    static void deleteRecursivelyQuietly(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temporary files.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup of temporary files.
        }
    }
}
