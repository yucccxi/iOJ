package me.iynotuo.judge.testcase.bundle;

import me.iynotuo.judge.protocol.TestcaseBundleFormat;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Writes one test case ZIP containing random-keyed {@code .in} and {@code .out} entries. */
public final class TestcaseZipWriter {

    public void write(Path target, String randomKey, String input, String output) throws IOException {
        try (OutputStream out = Files.newOutputStream(target);
             ZipOutputStream zip = new ZipOutputStream(out)) {
            writeEntry(zip, TestcaseBundleFormat.inputEntry(randomKey), input);
            writeEntry(zip, TestcaseBundleFormat.outputEntry(randomKey), output);
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, String value) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(value.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
