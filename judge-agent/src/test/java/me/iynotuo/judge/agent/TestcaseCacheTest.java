package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeBootstrapConfig;
import me.iynotuo.judge.protocol.JudgeHeartbeatResponse;
import me.iynotuo.judge.protocol.JudgeLanguageConfig;
import me.iynotuo.judge.protocol.JudgeNodeHeartbeatResponse;
import me.iynotuo.judge.protocol.JudgeNodeInfo;
import me.iynotuo.judge.protocol.JudgeResult;
import me.iynotuo.judge.protocol.JudgeTask;
import me.iynotuo.judge.protocol.JudgeTestcaseRef;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.TestcaseBundleFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestcaseCacheTest {

    @TempDir
    Path tempDir;

    @Test
    void downloadsOnceAndThenReusesTheCache() throws Exception {
        byte[] bundle = zip("cache-key", "1 2\n", "3\n");
        FakeClient client = new FakeClient(bundle);
        TestcaseCache cache = cache(client);
        JudgeTask task = task(7L, 11L, 1, sha256(bundle));

        AgentTestcase first = cache.loadOrFetch(task).get(0);
        AgentTestcase second = cache.loadOrFetch(task).get(0);

        assertThat(first.input()).isEqualTo("1 2\n");
        assertThat(second.output()).isEqualTo("3\n");
        assertThat(client.downloads).isEqualTo(1);
        assertThat(Files.readString(tempDir.resolve("7").resolve("11.sha256")).trim())
                .isEqualTo(sha256(bundle));
    }

    @Test
    void downloadsAgainWhenTheHashChanges() throws Exception {
        byte[] first = zip("first-key", "a\n", "b\n");
        byte[] second = zip("second-key", "c\n", "d\n");
        FakeClient client = new FakeClient(first);
        TestcaseCache cache = cache(client);

        cache.loadOrFetch(task(7L, 11L, 1, sha256(first)));
        client.bundle = second;
        cache.loadOrFetch(task(7L, 11L, 1, sha256(second)));

        assertThat(client.downloads).isEqualTo(2);
        assertThat(Files.readString(tempDir.resolve("7").resolve("11.sha256")).trim())
                .isEqualTo(sha256(second));
    }

    @Test
    void evictsTheOldestOtherProblemWhenCapacityIsExceeded() throws Exception {
        byte[] first = zip("first-key", "a\n", "b\n");
        byte[] second = zip("second-key", "c\n", "d\n");
        AgentProperties properties = properties(1L);
        FakeClient client = new FakeClient(first);
        TestcaseCache cache = new TestcaseCache(properties, client);

        cache.loadOrFetch(task(1L, 10L, 1, sha256(first)));
        Files.setLastModifiedTime(tempDir.resolve("1").resolve("10.zip"),
                java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z")));
        client.bundle = second;
        cache.loadOrFetch(task(2L, 20L, 1, sha256(second)));

        assertThat(Files.exists(tempDir.resolve("1").resolve("10.zip"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("2").resolve("20.zip"))).isTrue();
    }

    @Test
    void rejectsABundleWhoseHashDoesNotMatch() throws Exception {
        byte[] expected = zip("expected-key", "a\n", "b\n");
        byte[] actual = zip("actual-key", "c\n", "d\n");
        FakeClient client = new FakeClient(actual);
        TestcaseCache cache = cache(client);

        assertThatThrownBy(() -> cache.loadOrFetch(task(7L, 11L, 1, sha256(expected))))
                .isInstanceOf(TestcaseChangedException.class)
                .hasMessageContaining("哈希不一致");
        assertThat(Files.exists(tempDir.resolve("7").resolve("11.zip"))).isFalse();
    }

    @Test
    void reDownloadsWhenTheCachedBundleIsCorrupt() throws Exception {
        byte[] bundle = zip("cache-key", "a\n", "b\n");
        FakeClient client = new FakeClient(bundle);
        TestcaseCache cache = cache(client);

        cache.loadOrFetch(task(7L, 11L, 1, sha256(bundle)));
        Files.writeString(tempDir.resolve("7").resolve("11.zip"), "not a zip", StandardCharsets.UTF_8);

        assertThat(cache.loadOrFetch(task(7L, 11L, 1, sha256(bundle)))).hasSize(1);
        assertThat(client.downloads).isEqualTo(2);
    }

    @Test
    void bypassesTheCacheWhenDisabled() throws Exception {
        byte[] bundle = zip("cache-key", "a\n", "b\n");
        AgentProperties properties = properties(0);
        properties.getTestcaseCache().setEnabled(false);
        FakeClient client = new FakeClient(bundle);
        TestcaseCache cache = new TestcaseCache(properties, client);

        assertThat(cache.loadOrFetch(task(7L, 11L, 1, sha256(bundle)))).hasSize(1);
        assertThat(client.downloads).isEqualTo(1);
        assertThat(Files.exists(tempDir.resolve("7"))).isFalse();
    }

    private TestcaseCache cache(FakeClient client) {
        return new TestcaseCache(properties(2L * 1024 * 1024), client);
    }

    private AgentProperties properties(long maxBytes) {
        AgentProperties properties = new AgentProperties();
        properties.getTestcaseCache().setEnabled(true);
        properties.getTestcaseCache().setDirectory(tempDir.toString());
        properties.getTestcaseCache().setMaxBytes(maxBytes);
        return properties;
    }

    private JudgeTask task(long problemId, long testcaseId, int ordinal, String hash) {
        return new JudgeTask(
                1L,
                1L,
                problemId,
                "claim-token",
                300,
                Language.JAVA,
                "public class Main {}",
                1000,
                256,
                new JudgeLanguageConfig("Main.java", "javac Main.java", "java Main", null,
                        2.0, 64, 256, false, List.of("javac -version")),
                null,
                List.of(new JudgeTestcaseRef(testcaseId, ordinal, hash, 1024)));
    }

    private byte[] zip(String key, String input, String output) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            writeEntry(zip, TestcaseBundleFormat.inputEntry(key), input);
            writeEntry(zip, TestcaseBundleFormat.outputEntry(key), output);
        }
        return out.toByteArray();
    }

    private void writeEntry(ZipOutputStream zip, String name, String value) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(value.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static final class FakeClient implements JudgeAgentClient {

        private byte[] bundle;
        private int downloads;

        private FakeClient(byte[] bundle) {
            this.bundle = bundle;
        }

        @Override
        public JudgeBootstrapConfig fetchConfig() {
            return null;
        }

        @Override
        public List<JudgeTask> claim(int maxTasks, List<Language> languages) {
            return List.of();
        }

        @Override
        public void downloadTestcase(Long taskId, String claimToken, long testcaseId,
                                     String sha256, Path target) {
            downloads++;
            try {
                Files.write(target, bundle);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public JudgeNodeHeartbeatResponse heartbeatNode(JudgeNodeInfo info) {
            return new JudgeNodeHeartbeatResponse(90);
        }

        @Override
        public JudgeHeartbeatResponse heartbeatTask(Long taskId, String claimToken) {
            return new JudgeHeartbeatResponse(300, false);
        }

        @Override
        public void reportResult(Long taskId, JudgeResult result) {
        }

        @Override
        public void release(Long taskId, String claimToken, String reason) {
        }
    }
}
