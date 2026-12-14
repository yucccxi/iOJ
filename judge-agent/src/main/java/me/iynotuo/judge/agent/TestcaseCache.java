package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTestcaseRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Caches each test case ZIP under {@code directory/problemId/testcaseId.zip}.
 *
 * <p>A test case is downloaded only when its local hash is missing or differs from the reference
 * hash in the claimed task. Each ZIP is verified before it is moved into place, so a crash cannot
 * leave a partial bundle that looks current.</p>
 */
@Component
public class TestcaseCache {

    private static final Logger log = LoggerFactory.getLogger(TestcaseCache.class);

    private static final String BUNDLE_SUFFIX = ".zip";
    private static final String HASH_SUFFIX = ".sha256";

    private final AgentProperties properties;
    private final JudgeAgentClient client;
    private final Path root;
    private final boolean cacheUsable;
    private final ConcurrentHashMap<Long, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Object evictionLock = new Object();

    public TestcaseCache(AgentProperties properties, JudgeAgentClient client) {
        this.properties = properties;
        this.client = client;
        String configured = properties.getTestcaseCache().getDirectory();
        this.root = Path.of(configured == null || configured.isBlank()
                ? "./cache/testcases" : configured).toAbsolutePath().normalize();
        boolean usable = false;
        if (properties.getTestcaseCache().isEnabled()) {
            try {
                createDirectory(root);
                usable = true;
            } catch (IllegalStateException ex) {
                log.warn("测试数据缓存不可用，将直接下载: {}", ex.getMessage());
            }
        }
        this.cacheUsable = usable;
    }

    /**
     * Returns every test case referenced by the task, using the local cache where possible.
     *
     * @param cancelled checked between test cases and while a bundle is downloading; when it
     *                  becomes true the download aborts with {@link TaskCancelledException}
     */
    public List<AgentTestcase> loadOrFetch(JudgeTask task, BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        if (task.testcaseRefs().isEmpty()) {
            throw new IllegalStateException("任务没有测试数据");
        }
        if (!cacheUsable
                || !properties.getTestcaseCache().isEnabled()
                || task.problemId() == null) {
            return fetchUncached(task, cancelled);
        }

        Path problemDir = root.resolve(Long.toString(task.problemId()));
        ReentrantLock lock = locks.computeIfAbsent(task.problemId(), id -> new ReentrantLock());
        lock.lock();
        try {
            checkCancelled(cancelled);
            List<AgentTestcase> result = new ArrayList<>(task.testcaseRefs().size());
            for (JudgeTestcaseRef ref : task.testcaseRefs()) {
                checkCancelled(cancelled);
                result.add(loadOrFetchOne(task, ref, problemDir, cancelled));
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    private AgentTestcase loadOrFetchOne(JudgeTask task, JudgeTestcaseRef ref, Path problemDir,
                                         BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        String expected = normalizeHash(ref.sha256());
        Path bundle = problemDir.resolve(ref.id() + BUNDLE_SUFFIX);
        Path hashFile = problemDir.resolve(ref.id() + HASH_SUFFIX);
        if (isValidHash(expected)
                && Files.isRegularFile(bundle)
                && hashMatches(hashFile, expected)) {
            try {
                AgentTestcase cached = TestcaseZipReader.read(bundle, ref.id(), ref.ordinal(), expected);
                touch(bundle);
                log.debug("测试数据缓存命中 problemId={} testcaseId={} sha256={}",
                        task.problemId(), ref.id(), prefix(expected));
                return cached;
            } catch (IOException ex) {
                log.warn("测试数据缓存无法解析，重新下载 problemId={} testcaseId={}: {}",
                        task.problemId(), ref.id(), ex.getMessage());
                deleteQuietly(bundle);
                deleteQuietly(hashFile);
            }
        }

        downloadAndStore(task, ref, problemDir, bundle, hashFile, expected, cancelled);
        return TestcaseZipReader.read(bundle, ref.id(), ref.ordinal(), expected);
    }

    private void downloadAndStore(JudgeTask task, JudgeTestcaseRef ref, Path problemDir,
                                  Path bundle, Path hashFile, String expected,
                                  BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        createDirectory(problemDir);
        Path tempBundle = Files.createTempFile(problemDir, "bundle-", ".tmp");
        Path tempHash = null;
        try {
            setPermissions(tempBundle, "rw-------");
            client.downloadTestcase(task.taskId(), task.claimToken(), ref.id(), expected, tempBundle,
                    cancelled);
            checkCancelled(cancelled);
            String actual = sha256(tempBundle);
            if (!expected.equals(actual)) {
                throw new TestcaseChangedException("测试数据 bundle 哈希不一致: expected="
                        + prefix(expected) + " actual=" + prefix(actual));
            }
            moveAtomically(tempBundle, bundle);
            tempHash = Files.createTempFile(problemDir, "sha-", ".tmp");
            setPermissions(tempHash, "rw-------");
            Files.writeString(tempHash, expected + System.lineSeparator(), StandardCharsets.UTF_8);
            moveAtomically(tempHash, hashFile);
            touch(bundle);
            log.info("测试数据已缓存 problemId={} testcaseId={} sha256={}",
                    task.problemId(), ref.id(), prefix(expected));
            evictIfNeeded(problemDir);
        } finally {
            Files.deleteIfExists(tempBundle);
            if (tempHash != null) {
                Files.deleteIfExists(tempHash);
            }
        }
    }

    private List<AgentTestcase> fetchUncached(JudgeTask task, BooleanSupplier cancelled) throws Exception {
        checkCancelled(cancelled);
        List<AgentTestcase> result = new ArrayList<>(task.testcaseRefs().size());
        for (JudgeTestcaseRef ref : task.testcaseRefs()) {
            checkCancelled(cancelled);
            Path temp = Files.createTempFile("ioj-testcase-", ".zip");
            try {
                String expected = normalizeHash(ref.sha256());
                client.downloadTestcase(task.taskId(), task.claimToken(), ref.id(), expected, temp,
                        cancelled);
                checkCancelled(cancelled);
                String actual = sha256(temp);
                if (!expected.equals(actual)) {
                    throw new TestcaseChangedException("测试数据 bundle 哈希不一致: expected="
                            + prefix(expected) + " actual=" + prefix(actual));
                }
                result.add(TestcaseZipReader.read(temp, ref.id(), ref.ordinal(), expected));
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return result;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new TaskCancelledException();
        }
    }

    private void evictIfNeeded(Path keepDirectory) {
        long maxBytes = properties.getTestcaseCache().getMaxBytes();
        if (maxBytes <= 0) {
            return;
        }
        synchronized (evictionLock) {
            List<CacheEntry> entries = new ArrayList<>();
            long total = 0;
            try (Stream<Path> problemDirs = Files.list(root)) {
                for (Path problemDir : problemDirs.filter(Files::isDirectory).toList()) {
                    if (problemDir.equals(keepDirectory)) {
                        continue;
                    }
                    try (Stream<Path> files = Files.list(problemDir)) {
                        for (Path file : files.filter(Files::isRegularFile).toList()) {
                            if (!file.getFileName().toString().endsWith(BUNDLE_SUFFIX)) {
                                continue;
                            }
                            long size = Files.size(file);
                            long modified = Files.getLastModifiedTime(file).toMillis();
                            entries.add(new CacheEntry(file, size, modified));
                            total += size;
                        }
                    }
                }
            } catch (IOException ex) {
                log.warn("读取测试数据缓存目录失败: {}", ex.getMessage());
                return;
            }
            if (total <= maxBytes) {
                return;
            }
            entries.sort(Comparator.comparingLong(CacheEntry::modified));
            for (CacheEntry entry : entries) {
                if (total <= maxBytes) {
                    break;
                }
                Path bundle = entry.bundle();
                Path hash = bundle.resolveSibling(bundle.getFileName().toString()
                        .replace(BUNDLE_SUFFIX, HASH_SUFFIX));
                try {
                    Files.deleteIfExists(bundle);
                    Files.deleteIfExists(hash);
                    total -= entry.size();
                    log.info("淘汰测试数据缓存 file={} bytes={}", bundle, entry.size());
                } catch (IOException ex) {
                    log.warn("淘汰测试数据缓存失败 file={}: {}", bundle, ex.getMessage());
                }
            }
        }
    }

    private String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
        try (InputStream in = Files.newInputStream(file);
             DigestInputStream digestIn = new DigestInputStream(in, digest)) {
            byte[] buffer = new byte[8192];
            while (digestIn.read(buffer) >= 0) {
                // Drain the stream into the digest.
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean hashMatches(Path hashFile, String expected) {
        if (!Files.isRegularFile(hashFile)) {
            return false;
        }
        try {
            return Files.readString(hashFile, StandardCharsets.UTF_8).trim().equalsIgnoreCase(expected);
        } catch (IOException ex) {
            return false;
        }
    }

    private static String normalizeHash(String value) {
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isValidHash(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) {
                return false;
            }
        }
        return true;
    }

    private static String prefix(String hash) {
        return hash == null ? "null" : hash.substring(0, Math.min(12, hash.length()));
    }

    private static void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        } catch (IOException ignored) {
            // LRU ordering is best effort.
        }
    }

    private static void createDirectory(Path directory) {
        try {
            Files.createDirectories(directory);
            setPermissions(directory, "rwx------");
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建测试数据缓存目录: " + directory, ex);
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void setPermissions(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (IOException | UnsupportedOperationException ignored) {
            // Non-POSIX file systems keep their defaults.
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort; the next cache check can retry.
        }
    }

    private record CacheEntry(Path bundle, long size, long modified) {
    }
}
