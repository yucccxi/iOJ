package me.iynotuo.judge.testcase.repository;

import me.iynotuo.judge.testcase.bundle.StagedTestcase;
import me.iynotuo.judge.testcase.bundle.TestcaseZipReader;
import me.iynotuo.judge.testcase.bundle.TestcaseZipWriter;
import me.iynotuo.judge.testcase.model.TestcaseBundle;
import me.iynotuo.judge.testcase.model.TestcaseContent;
import me.iynotuo.judge.testcase.model.TestcaseInfo;
import me.iynotuo.judge.testcase.model.TestcaseInput;
import me.iynotuo.judge.testcase.model.TestcaseManifest;
import me.iynotuo.judge.testcase.model.TestcaseRef;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Stores each problem's test cases as one ZIP per test case under a local root directory.
 *
 * <p>Every mutation takes the problem's write lock, writes bundle files first, then atomically
 * replaces {@code manifest.json}. Readers take the read lock, so they never see a manifest that
 * points to a missing or half-written bundle.</p>
 */
@Component
public class FileSystemTestcaseRepository implements TestcaseRepository {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Path root;
    private final Path stagingRoot;
    private final TestcaseZipWriter zipWriter = new TestcaseZipWriter();
    private final ConcurrentHashMap<Long, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    public FileSystemTestcaseRepository(TestcaseRepositoryProperties properties) {
        this.root = Path.of(properties.getRoot()).toAbsolutePath().normalize();
        this.stagingRoot = this.root.resolve(".staging");
        TestcaseStaging.deleteRecursivelyQuietly(this.stagingRoot);
    }

    @Override
    public List<TestcaseInfo> list(long problemId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            return readManifest(problemId).getTestcases().stream().map(this::toInfo).toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<TestcaseInfo> findInfo(long problemId, long testcaseId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            return findEntry(readManifest(problemId), testcaseId).map(this::toInfo);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<TestcaseContent> findContent(long problemId, long testcaseId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            TestcaseManifest.Entry entry = findEntry(readManifest(problemId), testcaseId).orElse(null);
            if (entry == null) {
                return Optional.empty();
            }
            try {
                return Optional.of(TestcaseZipReader.read(bundlePath(problemId, entry.getBundle()),
                        entry.getId(), entry.getOrdinal()));
            } catch (IOException ex) {
                throw new TestcaseRepositoryException("读取测试用例失败: " + bundlePath(problemId, entry.getBundle()), ex);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public TestcaseInfo add(long problemId, String input, String output, int maxTestcases) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            TestcaseManifest manifest = readManifest(problemId);
            if (manifest.getTestcases().size() >= maxTestcases) {
                throw new TestcaseLimitExceededException(problemId, maxTestcases);
            }
            int ordinal = manifest.getTestcases().stream()
                    .mapToInt(TestcaseManifest.Entry::getOrdinal)
                    .max()
                    .orElse(0) + 1;
            TestcaseManifest.Entry entry = createEntry(problemId, manifest.getTestcases(),
                    input, output, ordinal);
            List<TestcaseManifest.Entry> updated = new ArrayList<>(manifest.getTestcases());
            updated.add(entry);
            try {
                writeManifest(problemId, manifestOf(problemId, updated));
            } catch (RuntimeException ex) {
                deleteQuietly(bundlePath(problemId, entry.getBundle()));
                throw ex;
            }
            return toInfo(entry);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<TestcaseInfo> replace(long problemId, List<TestcaseInput> testcases) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            TestcaseManifest old = readManifest(problemId);
            List<TestcaseManifest.Entry> created = new ArrayList<>(testcases.size());
            try {
                for (int i = 0; i < testcases.size(); i++) {
                    TestcaseInput input = testcases.get(i);
                    created.add(createEntry(problemId, created, input.input(), input.output(), i + 1));
                }
                writeManifest(problemId, manifestOf(problemId, created));
            } catch (RuntimeException ex) {
                created.forEach(entry -> deleteQuietly(bundlePath(problemId, entry.getBundle())));
                throw ex;
            }

            Set<String> currentBundles = created.stream()
                    .map(TestcaseManifest.Entry::getBundle)
                    .collect(Collectors.toSet());
            old.getTestcases().stream()
                    .filter(entry -> !currentBundles.contains(entry.getBundle()))
                    .forEach(entry -> deleteQuietly(bundlePath(problemId, entry.getBundle())));
            return created.stream().map(this::toInfo).toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public TestcaseStaging createStaging(long problemId) {
        try {
            Files.createDirectories(stagingRoot);
            Path directory = stagingRoot.resolve(UUID.randomUUID().toString().replace("-", ""));
            Files.createDirectory(directory);
            return new TestcaseStaging(problemId, directory);
        } catch (IOException ex) {
            throw new TestcaseRepositoryException("创建测试用例 staging 目录失败", ex);
        }
    }

    @Override
    public List<TestcaseInfo> replaceStaged(long problemId, TestcaseStaging staging) {
        if (staging.problemId() != problemId) {
            throw new TestcaseRepositoryException("测试用例 staging 不属于该题目");
        }
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            TestcaseManifest old = readManifest(problemId);
            List<StagedTestcase> staged = staging.testcases();
            List<TestcaseManifest.Entry> created = new ArrayList<>(staged.size());
            List<Path> moved = new ArrayList<>(staged.size());
            try {
                Files.createDirectories(problemDir(problemId));
                for (int i = 0; i < staged.size(); i++) {
                    TestcaseManifest.Entry entry = toManifestEntry(staged.get(i), i + 1, created);
                    Path target = bundlePath(problemId, entry.getBundle());
                    moveNewBundle(staged.get(i).path(), target);
                    moved.add(target);
                    created.add(entry);
                }
                writeManifest(problemId, manifestOf(problemId, created));
            } catch (IOException ex) {
                moved.forEach(FileSystemTestcaseRepository::deleteQuietly);
                throw new TestcaseRepositoryException("提交测试用例失败: problemId=" + problemId, ex);
            } catch (RuntimeException ex) {
                moved.forEach(FileSystemTestcaseRepository::deleteQuietly);
                throw ex;
            }

            Set<String> currentBundles = created.stream()
                    .map(TestcaseManifest.Entry::getBundle)
                    .collect(Collectors.toSet());
            old.getTestcases().stream()
                    .filter(entry -> !currentBundles.contains(entry.getBundle()))
                    .forEach(entry -> deleteQuietly(bundlePath(problemId, entry.getBundle())));
            return created.stream().map(this::toInfo).toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<TestcaseInfo> appendStaged(long problemId, TestcaseStaging staging, int maxTestcases) {
        if (staging.problemId() != problemId) {
            throw new TestcaseRepositoryException("测试用例 staging 不属于该题目");
        }
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            TestcaseManifest manifest = readManifest(problemId);
            List<TestcaseManifest.Entry> existing = new ArrayList<>(manifest.getTestcases());
            List<StagedTestcase> staged = staging.testcases();
            if (staged.isEmpty()) {
                return existing.stream().map(this::toInfo).toList();
            }
            if ((long) existing.size() + staged.size() > maxTestcases) {
                throw new TestcaseLimitExceededException(problemId, maxTestcases);
            }
            int nextOrdinal = existing.stream()
                    .mapToInt(TestcaseManifest.Entry::getOrdinal)
                    .max()
                    .orElse(0) + 1;
            List<TestcaseManifest.Entry> all = new ArrayList<>(existing);
            List<Path> moved = new ArrayList<>(staged.size());
            try {
                Files.createDirectories(problemDir(problemId));
                for (StagedTestcase item : staged) {
                    TestcaseManifest.Entry entry = toManifestEntry(item, nextOrdinal++, all);
                    Path target = bundlePath(problemId, entry.getBundle());
                    moveNewBundle(item.path(), target);
                    moved.add(target);
                    all.add(entry);
                }
                writeManifest(problemId, manifestOf(problemId, all));
            } catch (IOException ex) {
                moved.forEach(FileSystemTestcaseRepository::deleteQuietly);
                throw new TestcaseRepositoryException("提交测试用例失败: problemId=" + problemId, ex);
            } catch (RuntimeException ex) {
                moved.forEach(FileSystemTestcaseRepository::deleteQuietly);
                throw ex;
            }
            return all.stream().map(this::toInfo).toList();
        } finally {
            lock.unlock();
        }
    }

    private TestcaseManifest.Entry toManifestEntry(StagedTestcase staged,
                                                   int ordinal,
                                                   List<TestcaseManifest.Entry> existing) {
        TestcaseManifest.Entry entry = new TestcaseManifest.Entry();
        entry.setId(randomId(existing));
        entry.setOrdinal(ordinal);
        entry.setBundle(staged.bundle());
        entry.setSha256(staged.sha256());
        entry.setBundleSize(staged.bundleSize());
        entry.setInputBytes(staged.inputBytes());
        entry.setOutputBytes(staged.outputBytes());
        entry.setCreatedAt(LocalDateTime.now().toString());
        return entry;
    }

    private static void moveNewBundle(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            throw new TestcaseRepositoryException("测试用例 bundle 名称冲突: " + target);
        }
        moveAtomically(source, target);
    }

    @Override
    public void delete(long problemId, long testcaseId) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            TestcaseManifest manifest = readManifest(problemId);
            TestcaseManifest.Entry entry = findEntry(manifest, testcaseId)
                    .orElseThrow(() -> new TestcaseNotFoundException(problemId, testcaseId));
            List<TestcaseManifest.Entry> updated = manifest.getTestcases().stream()
                    .filter(item -> item.getId() != testcaseId)
                    .toList();
            writeManifest(problemId, manifestOf(problemId, updated));
            deleteQuietly(bundlePath(problemId, entry.getBundle()));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int count(long problemId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            return readManifest(problemId).getTestcases().size();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<TestcaseRef> listRefs(long problemId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            return readManifest(problemId).getTestcases().stream()
                    .map(entry -> new TestcaseRef(entry.getId(), entry.getOrdinal(),
                            entry.getSha256(), entry.getBundleSize()))
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<TestcaseBundle> findBundle(long problemId, long testcaseId) {
        ReentrantReadWriteLock.ReadLock lock = lockFor(problemId).readLock();
        lock.lock();
        try {
            TestcaseManifest.Entry entry = findEntry(readManifest(problemId), testcaseId).orElse(null);
            if (entry == null) {
                return Optional.empty();
            }
            Path path = bundlePath(problemId, entry.getBundle());
            if (!Files.isRegularFile(path)) {
                throw new TestcaseRepositoryException("测试用例 bundle 不存在: " + path);
            }
            try {
                return Optional.of(new TestcaseBundle(Files.newInputStream(path),
                        entry.getSha256(), entry.getBundleSize()));
            } catch (IOException ex) {
                throw new TestcaseRepositoryException("打开测试用例 bundle 失败: " + path, ex);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteProblem(long problemId) {
        ReentrantReadWriteLock.WriteLock lock = lockFor(problemId).writeLock();
        lock.lock();
        try {
            Path problemDir = problemDir(problemId);
            if (!Files.exists(problemDir)) {
                return;
            }
            try (Stream<Path> paths = Files.walk(problemDir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ex) {
                        throw new TestcaseRepositoryException("删除测试用例文件失败: " + path, ex);
                    }
                });
            } catch (IOException ex) {
                throw new TestcaseRepositoryException("删除题目测试用例目录失败: " + problemDir, ex);
            }
        } finally {
            lock.unlock();
        }
    }

    private TestcaseManifest.Entry createEntry(long problemId,
                                               List<TestcaseManifest.Entry> existing,
                                               String input,
                                               String output,
                                               int ordinal) {
        String key = UUID.randomUUID().toString().replace("-", "");
        String bundle = key + ".zip";
        Path target = bundlePath(problemId, bundle);
        try {
            Files.createDirectories(problemDir(problemId));
            Path temp = Files.createTempFile(problemDir(problemId), "bundle-", ".tmp");
            try {
                zipWriter.write(temp, key, input, output);
                moveAtomically(temp, target);
            } finally {
                Files.deleteIfExists(temp);
            }

            TestcaseManifest.Entry entry = new TestcaseManifest.Entry();
            entry.setId(randomId(existing));
            entry.setOrdinal(ordinal);
            entry.setBundle(bundle);
            entry.setSha256(sha256(target));
            entry.setBundleSize(Files.size(target));
            entry.setInputBytes(input.getBytes(StandardCharsets.UTF_8).length);
            entry.setOutputBytes(output.getBytes(StandardCharsets.UTF_8).length);
            entry.setCreatedAt(LocalDateTime.now().toString());
            return entry;
        } catch (IOException ex) {
            throw new TestcaseRepositoryException("写入测试用例 bundle 失败: " + target, ex);
        }
    }

    private TestcaseManifest readManifest(long problemId) {
        Path path = manifestPath(problemId);
        if (!Files.isRegularFile(path)) {
            return manifestOf(problemId, List.of());
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            TestcaseManifest manifest = JSON.readValue(json, TestcaseManifest.class);
            if (manifest == null) {
                throw new TestcaseRepositoryException("测试用例 manifest 为空: " + path);
            }
            manifest.setProblemId(problemId);
            if (manifest.getTestcases() == null) {
                manifest.setTestcases(new ArrayList<>());
            }
            return manifest;
        } catch (TestcaseRepositoryException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new TestcaseRepositoryException("读取测试用例 manifest 失败: " + path, ex);
        }
    }

    private void writeManifest(long problemId, TestcaseManifest manifest) {
        Path dir = problemDir(problemId);
        Path target = manifestPath(problemId);
        try {
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, "manifest-", ".tmp");
            try {
                Files.writeString(temp, JSON.writeValueAsString(manifest), StandardCharsets.UTF_8);
                moveAtomically(temp, target);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ex) {
            throw new TestcaseRepositoryException("写入测试用例 manifest 失败: " + target, ex);
        }
    }

    private static TestcaseManifest manifestOf(long problemId, List<TestcaseManifest.Entry> entries) {
        TestcaseManifest manifest = new TestcaseManifest();
        manifest.setProblemId(problemId);
        manifest.setTestcases(new ArrayList<>(entries));
        return manifest;
    }

    private static Optional<TestcaseManifest.Entry> findEntry(TestcaseManifest manifest, long testcaseId) {
        return manifest.getTestcases().stream()
                .filter(entry -> entry.getId() == testcaseId)
                .findFirst();
    }

    private TestcaseInfo toInfo(TestcaseManifest.Entry entry) {
        return new TestcaseInfo(entry.getId(), entry.getOrdinal(), entry.getInputBytes(),
                entry.getOutputBytes(), parseCreatedAt(entry.getCreatedAt()));
    }

    private static LocalDateTime parseCreatedAt(String value) {
        if (value == null || value.isBlank()) {
            return LocalDateTime.MIN;
        }
        try {
            return LocalDateTime.parse(value);
        } catch (RuntimeException ex) {
            throw new TestcaseRepositoryException("测试用例 createdAt 非法: " + value, ex);
        }
    }

    private static long randomId(List<TestcaseManifest.Entry> existing) {
        Set<Long> ids = existing.stream().map(TestcaseManifest.Entry::getId).collect(Collectors.toCollection(HashSet::new));
        long id;
        do {
            id = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        } while (ids.contains(id));
        return id;
    }

    private Path problemDir(long problemId) {
        return root.resolve(Long.toString(problemId));
    }

    private Path manifestPath(long problemId) {
        return problemDir(problemId).resolve("manifest.json");
    }

    private Path bundlePath(long problemId, String bundle) {
        Path dir = problemDir(problemId);
        Path path = dir.resolve(bundle).normalize();
        if (!path.startsWith(dir)) {
            throw new TestcaseRepositoryException("非法测试用例 bundle 路径: " + bundle);
        }
        return path;
    }

    private ReentrantReadWriteLock lockFor(long problemId) {
        return locks.computeIfAbsent(problemId, id -> new ReentrantReadWriteLock());
    }

    private static String sha256(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new TestcaseRepositoryException("计算测试用例 bundle 哈希失败: " + file, ex);
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Orphan cleanup is best effort; manifest no longer references the file.
        }
    }
}
