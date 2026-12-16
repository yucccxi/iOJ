package me.iynotuo.judge.testcase.bundle;

import me.iynotuo.judge.testcase.model.TestcaseContent;

import me.iynotuo.judge.protocol.TestcaseBundleFormat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Reads the input/output entries of one test case ZIP. */
public final class TestcaseZipReader {

    private TestcaseZipReader() {
    }

    public static TestcaseContent read(Path file, long id, int ordinal) throws IOException {
        String input = null;
        String output = null;
        try (InputStream in = Files.newInputStream(file);
             ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (TestcaseBundleFormat.isInputEntry(entry.getName())) {
                    input = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                } else if (TestcaseBundleFormat.isOutputEntry(entry.getName())) {
                    output = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        if (input == null || output == null) {
            throw new IOException("测试用例 bundle 缺少 .in/.out 条目: " + file);
        }
        return new TestcaseContent(id, ordinal, input, output);
    }
}
