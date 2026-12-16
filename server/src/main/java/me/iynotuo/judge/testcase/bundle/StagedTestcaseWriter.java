package me.iynotuo.judge.testcase.bundle;

import me.iynotuo.judge.protocol.TestcaseBundleFormat;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Streams one test case's input and output directly from the JSON parser into a bundle ZIP.
 *
 * <p>The field content is encoded as UTF-8 on the fly and never has to be converted into a
 * complete {@code byte[]}; the configured byte limit is enforced while writing.</p>
 */
public final class StagedTestcaseWriter {

    public static final class FieldTooLargeException extends RuntimeException {
        private final boolean input;

        FieldTooLargeException(boolean input) {
            super("test case field too large", null, false, false);
            this.input = input;
        }

        public boolean input() {
            return input;
        }
    }

    public static final class StagingIOException extends RuntimeException {
        StagingIOException(Throwable cause) {
            super(cause);
        }
    }

    private final Path target;
    private final String key;
    private final String bundle;
    private final long maxFieldBytes;
    private final ZipOutputStream zip;
    private boolean inputWritten;
    private boolean outputWritten;
    private int inputBytes;
    private int outputBytes;
    private boolean zipClosed;
    private boolean finished;

    public StagedTestcaseWriter(Path directory, int maxFieldBytes) {
        this.key = UUID.randomUUID().toString().replace("-", "");
        this.bundle = key + ".zip";
        this.target = directory.resolve(bundle);
        this.maxFieldBytes = maxFieldBytes;
        try {
            Files.createDirectories(directory);
            this.zip = new ZipOutputStream(Files.newOutputStream(target));
        } catch (IOException ex) {
            throw new StagingIOException(ex);
        }
    }

    public void writeField(boolean input, Consumer<Writer> content) {
        if ((input && inputWritten) || (!input && outputWritten)) {
            throw new IllegalStateException("test case field already written");
        }
        String entryName = input
                ? TestcaseBundleFormat.inputEntry(key)
                : TestcaseBundleFormat.outputEntry(key);
        try {
            ZipEntry entry = new ZipEntry(entryName);
            entry.setTime(0);
            zip.putNextEntry(entry);
            LimitedEntryOutputStream limited = new LimitedEntryOutputStream(zip, maxFieldBytes, input);
            OutputStreamWriter writer = new OutputStreamWriter(limited, StandardCharsets.UTF_8);
            content.accept(writer);
            writer.flush();
            long bytes = limited.count();
            zip.closeEntry();
            if (input) {
                inputWritten = true;
                inputBytes = Math.toIntExact(bytes);
            } else {
                outputWritten = true;
                outputBytes = Math.toIntExact(bytes);
            }
        } catch (IOException ex) {
            throw new StagingIOException(ex);
        }
    }

    public StagedTestcase finish() {
        if (!inputWritten || !outputWritten) {
            throw new IllegalStateException("test case is missing input or output");
        }
        try {
            zip.finish();
            zip.close();
            zipClosed = true;
            long size = Files.size(target);
            String sha256 = sha256(target);
            finished = true;
            return new StagedTestcase(target, bundle, sha256, size, inputBytes, outputBytes);
        } catch (IOException ex) {
            throw new StagingIOException(ex);
        }
    }

    public void abort() {
        if (!zipClosed) {
            try {
                zip.close();
            } catch (IOException ignored) {
                // The temporary bundle is deleted below.
            }
            zipClosed = true;
        }
        if (!finished) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
                // Staging directory cleanup will remove the remaining file.
            }
        }
    }

    private static final class LimitedEntryOutputStream extends OutputStream {

        private final ZipOutputStream target;
        private final long limit;
        private final boolean input;
        private long count;

        private LimitedEntryOutputStream(ZipOutputStream target, long limit, boolean input) {
            this.target = target;
            this.limit = limit;
            this.input = input;
        }

        long count() {
            return count;
        }

        @Override
        public void write(int b) throws IOException {
            ensureCapacity(1);
            try {
                target.write(b);
            } catch (IOException ex) {
                throw new StagingIOException(ex);
            }
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return;
            }
            ensureCapacity(len);
            try {
                target.write(b, off, len);
            } catch (IOException ex) {
                throw new StagingIOException(ex);
            }
            count += len;
        }

        private void ensureCapacity(long additional) {
            if (count + additional > limit) {
                throw new FieldTooLargeException(input);
            }
        }
    }

    private static String sha256(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new StagingIOException(ex);
        }
    }
}
