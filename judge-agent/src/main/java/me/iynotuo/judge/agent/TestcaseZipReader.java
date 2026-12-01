package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.TestcaseBundleFormat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Reads one per-test-case ZIP with random {@code .in} / {@code .out} entries. */
final class TestcaseZipReader {

    private TestcaseZipReader() {
    }

    static AgentTestcase read(Path file, long id, int ordinal, String sha256) throws IOException {
        try (InputStream in = Files.newInputStream(file);
             ZipInputStream zip = new ZipInputStream(in)) {
            String input = null;
            String output = null;
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (TestcaseBundleFormat.isInputEntry(entry.getName())) {
                    input = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                } else if (TestcaseBundleFormat.isOutputEntry(entry.getName())) {
                    output = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            if (input == null || output == null) {
                throw new IOException("测试用例 bundle 缺少 .in/.out 条目: " + file);
            }
            return new AgentTestcase(id, ordinal, input, output, sha256);
        }
    }
}
