package me.iynotuo.judge.testcase.repository;

import me.iynotuo.judge.testcase.bundle.StagedTestcase;
import me.iynotuo.judge.testcase.model.TestcaseBundle;
import me.iynotuo.judge.testcase.model.TestcaseContent;
import me.iynotuo.judge.testcase.model.TestcaseInfo;
import me.iynotuo.judge.testcase.model.TestcaseInput;
import me.iynotuo.judge.testcase.model.TestcaseRef;

import java.util.List;
import java.util.Optional;

/**
 * Stores one problem's test cases on the server's local disk.
 *
 * <p>Implementations must make each mutation atomic from a reader's perspective and serialize
 * mutations per problem.</p>
 */
public interface TestcaseRepository {

    List<TestcaseInfo> list(long problemId);

    Optional<TestcaseInfo> findInfo(long problemId, long testcaseId);

    Optional<TestcaseContent> findContent(long problemId, long testcaseId);

    TestcaseInfo add(long problemId, String input, String output, int maxTestcases);

    List<TestcaseInfo> replace(long problemId, List<TestcaseInput> testcases);

    TestcaseStaging createStaging(long problemId);

    List<TestcaseInfo> replaceStaged(long problemId, TestcaseStaging staging);

    List<TestcaseInfo> appendStaged(long problemId, TestcaseStaging staging, int maxTestcases);

    void delete(long problemId, long testcaseId);

    int count(long problemId);

    List<TestcaseRef> listRefs(long problemId);

    Optional<TestcaseBundle> findBundle(long problemId, long testcaseId);

    void deleteProblem(long problemId);
}
