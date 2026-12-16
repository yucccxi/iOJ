package me.iynotuo.judge.problem.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.config.ProblemProperties;
import me.iynotuo.judge.problem.dto.TestcaseSummaryVO;
import me.iynotuo.judge.security.LoginUser;
import me.iynotuo.judge.testcase.archive.TestcaseArchiveParser;
import me.iynotuo.judge.testcase.model.TestcaseInfo;
import me.iynotuo.judge.testcase.repository.TestcaseLimitExceededException;
import me.iynotuo.judge.testcase.repository.TestcaseRepository;
import me.iynotuo.judge.testcase.repository.TestcaseRepositoryException;
import me.iynotuo.judge.testcase.repository.TestcaseStaging;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Semaphore;

/**
 * ZIP archive import for test cases. Parsing happens outside the problem write lock into a
 * staging directory, then the repository commits the whole batch atomically.
 */
@Service
public class TestcaseArchiveService {

    private final ProblemService problemService;
    private final TestcaseRepository testcaseRepository;
    private final TestcaseArchiveParser archiveParser;
    private final ProblemProperties properties;
    private final Semaphore importPermits;

    public TestcaseArchiveService(ProblemService problemService,
                                  TestcaseRepository testcaseRepository,
                                  TestcaseArchiveParser archiveParser,
                                  ProblemProperties properties) {
        this.problemService = problemService;
        this.testcaseRepository = testcaseRepository;
        this.archiveParser = archiveParser;
        this.properties = properties;
        this.importPermits = new Semaphore(Math.max(1, properties.getMaxTestcaseImportConcurrency()), true);
    }

    public List<TestcaseSummaryVO> replace(LoginUser current, Long problemId, MultipartFile file) {
        return importArchive(current, problemId, file, true);
    }

    public List<TestcaseSummaryVO> append(LoginUser current, Long problemId, MultipartFile file) {
        return importArchive(current, problemId, file, false);
    }

    private List<TestcaseSummaryVO> importArchive(LoginUser current,
                                                  Long problemId,
                                                  MultipartFile file,
                                                  boolean replace) {
        problemService.assertManageable(current, problemId);
        validateUpload(file);

        boolean acquired = false;
        try {
            importPermits.acquire();
            acquired = true;
            try (TestcaseStaging staging = testcaseRepository.createStaging(problemId)) {
                InputStream input = null;
                try {
                    input = file.getInputStream();
                    archiveParser.parse(input, staging,
                            properties.getMaxTestcaseArchiveBytes(),
                            properties.getMaxTestcaseJsonBytes(),
                            properties.getMaxTestcases(),
                            properties.getMaxTestcaseBytes());
                } catch (IOException ex) {
                    throw new TestcaseRepositoryException("读取上传的 ZIP 文件失败", ex);
                } finally {
                    if (input != null) {
                        try {
                            input.close();
                        } catch (IOException ignored) {
                            // The servlet multipart temporary file is cleaned up by the container.
                        }
                    }
                }

                List<TestcaseInfo> stored;
                try {
                    stored = replace
                            ? testcaseRepository.replaceStaged(problemId, staging)
                            : testcaseRepository.appendStaged(problemId, staging,
                            properties.getMaxTestcases());
                } catch (TestcaseLimitExceededException ex) {
                    throw BusinessException.of(ErrorCode.TESTCASE_LIMIT_EXCEEDED,
                            "测试点数量超出上限: " + properties.getMaxTestcases());
                }
                if (!problemService.exists(problemId)) {
                    try {
                        testcaseRepository.deleteProblem(problemId);
                    } catch (RuntimeException ignored) {
                        // The problem deletion will remove the directory; best-effort cleanup.
                    }
                    throw BusinessException.of(ErrorCode.PROBLEM_NOT_FOUND);
                }
                return stored.stream()
                        .sorted(Comparator.comparingInt(TestcaseInfo::ordinal))
                        .map(this::toSummary)
                        .toList();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.of(ErrorCode.INTERNAL_ERROR, "上传处理被中断");
        } finally {
            if (acquired) {
                importPermits.release();
            }
        }
    }

    private void validateUpload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "请上传非空的 ZIP 文件");
        }
        if (file.getSize() > properties.getMaxTestcaseArchiveBytes()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST,
                    "ZIP 包不能超过 " + properties.getMaxTestcaseArchiveBytes() + " 字节");
        }
    }

    private TestcaseSummaryVO toSummary(TestcaseInfo info) {
        TestcaseSummaryVO summary = new TestcaseSummaryVO();
        summary.setId(Long.toString(info.id()));
        summary.setOrdinal(info.ordinal());
        summary.setInputBytes(info.inputBytes());
        summary.setOutputBytes(info.outputBytes());
        summary.setCreatedAt(info.createdAt());
        return summary;
    }
}
