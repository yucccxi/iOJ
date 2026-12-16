package me.iynotuo.judge.testcase.archive;

import me.iynotuo.judge.testcase.bundle.StagedTestcase;
import me.iynotuo.judge.testcase.bundle.StagedTestcaseWriter;
import me.iynotuo.judge.testcase.repository.TestcaseRepositoryException;
import me.iynotuo.judge.testcase.repository.TestcaseStaging;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import org.springframework.stereotype.Component;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Streaming parser for a test case ZIP archive containing a single root {@code testcases.json}.
 *
 * <p>The archive is never loaded as a whole into memory: ZIP entries are inflated through a
 * counting stream, JSON tokens are parsed with Jackson's streaming parser, and each
 * {@code input}/{@code output} string is encoded directly into the staged bundle ZIP.</p>
 */
@Component
public class TestcaseArchiveParser {

    private static final String ENTRY_NAME = "testcases.json";
    private static final int MAX_NESTING_DEPTH = 16;
    private static final int MAX_EOCD_BYTES = 22 + 0xFFFF;
    private static final byte[] EOCD_SIGNATURE = {0x50, 0x4b, 0x05, 0x06};

    public void parse(InputStream archive,
                      TestcaseStaging staging,
                      long maxArchiveBytes,
                      long maxJsonBytes,
                      int maxTestcases,
                      int maxTestcaseBytes) {
        LimitedInputStream archiveBytes = new LimitedInputStream(
                archive, maxArchiveBytes, archiveTooLargeMessage(maxArchiveBytes), true);
        try (ZipInputStream zip = new ZipInputStream(archiveBytes)) {
            ZipEntry entry = zip.getNextEntry();
            if (entry == null) {
                throw badArchive("ZIP 压缩包为空");
            }
            if (entry.isDirectory() || !ENTRY_NAME.equals(entry.getName())) {
                throw badArchive("ZIP 压缩包只能包含根目录下的 testcases.json");
            }
            if (entry.getSize() > maxJsonBytes) {
                throw badArchive(jsonTooLargeMessage(maxJsonBytes));
            }

            LimitedInputStream jsonBytes = new LimitedInputStream(
                    zip, maxJsonBytes, jsonTooLargeMessage(maxJsonBytes), false);
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            Reader decoded = new InputStreamReader(jsonBytes, decoder);
            PushbackReader reader = new PushbackReader(decoded, 1);
            try {
                int first = reader.read();
                if (first == -1) {
                    throw badArchive("testcases.json 内容为空");
                }
                if (first != '\uFEFF') {
                    reader.unread(first);
                }
            } catch (CharacterCodingException ex) {
                throw badArchive("testcases.json 必须是合法的 UTF-8 编码");
            } catch (IOException ex) {
                throw translateIOException(ex);
            }

            parseJson(reader, staging, maxTestcases, maxTestcaseBytes);

            try {
                drain(reader);
                drain(jsonBytes);
                zip.closeEntry();
                if (zip.getNextEntry() != null) {
                    throw badArchive("ZIP 压缩包只能包含根目录下的 testcases.json");
                }
                // ZipInputStream stops reading at the central directory; drain the remaining
                // archive bytes and verify that a complete EOCD record terminates the file.
                drain(archiveBytes);
                if (!hasValidEocd(archiveBytes.tail())) {
                    throw badArchive("ZIP 压缩包损坏或格式不正确");
                }
            } catch (CharacterCodingException ex) {
                throw badArchive("testcases.json 必须是合法的 UTF-8 编码");
            } catch (IOException ex) {
                throw translateIOException(ex);
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (LimitExceededException ex) {
            throw badArchive(ex.getMessage());
        } catch (StagedTestcaseWriter.StagingIOException ex) {
            throw new TestcaseRepositoryException("写入测试点 bundle 失败", ex);
        } catch (TestcaseRepositoryException ex) {
            throw ex;
        } catch (IOException ex) {
            throw translateIOException(ex);
        }
    }

    private void parseJson(Reader reader,
                           TestcaseStaging staging,
                           int maxTestcases,
                           int maxTestcaseBytes) {
        JsonFactory factory = JsonFactory.builder()
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxNestingDepth(MAX_NESTING_DEPTH)
                        .maxStringLength(Math.max(1, maxTestcaseBytes))
                        .build())
                .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
                .build();
        try (JsonParser parser = factory.createParser(reader)) {
            JsonToken token = parser.nextToken();
            if (token != JsonToken.START_ARRAY) {
                throw badArchive("testcases.json 顶层必须是 JSON 数组");
            }
            int count = 0;
            while (true) {
                token = parser.nextToken();
                if (token == JsonToken.END_ARRAY) {
                    break;
                }
                if (token == null) {
                    throw badArchive("testcases.json 格式不正确");
                }
                if (token != JsonToken.START_OBJECT) {
                    throw badArchive("testcases.json 的元素必须是 JSON 对象");
                }
                count++;
                if (count > maxTestcases) {
                    throw BusinessException.of(ErrorCode.TESTCASE_LIMIT_EXCEEDED,
                            "测试点数量超出上限: " + maxTestcases);
                }
                parseCase(parser, staging, maxTestcaseBytes);
            }
            if (parser.nextToken() != null) {
                throw badArchive("testcases.json 数组后存在多余内容");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (TestcaseRepositoryException ex) {
            throw ex;
        } catch (StagedTestcaseWriter.FieldTooLargeException ex) {
            throw badArchive(fieldTooLargeMessage(ex.input(), maxTestcaseBytes));
        } catch (StagedTestcaseWriter.StagingIOException ex) {
            throw new TestcaseRepositoryException("写入测试点 bundle 失败", ex);
        } catch (StreamConstraintsException ex) {
            throw badArchive("testcases.json 包含超过限制的字符串或结构");
        } catch (StreamReadException ex) {
            throw translateJacksonReadException(ex);
        } catch (JacksonIOException ex) {
            throw translateIOException(ex);
        } catch (tools.jackson.core.JacksonException ex) {
            Throwable cause = findCause(ex, CharacterCodingException.class);
            if (cause != null) {
                throw badArchive("testcases.json 必须是合法的 UTF-8 编码");
            }
            cause = findCause(ex, LimitExceededException.class);
            if (cause != null) {
                throw badArchive(cause.getMessage());
            }
            cause = findCause(ex, ZipException.class);
            if (cause != null) {
                throw badArchive("ZIP 压缩包损坏或格式不正确");
            }
            throw badArchive("testcases.json 格式不正确");
        }
    }

    private void parseCase(JsonParser parser, TestcaseStaging staging, int maxTestcaseBytes) {
        StagedTestcaseWriter writer = staging.newCaseWriter(maxTestcaseBytes);
        boolean success = false;
        try {
            boolean inputSeen = false;
            boolean outputSeen = false;
            String fieldName;
            while ((fieldName = parser.nextName()) != null) {
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    throw badArchive("testcases.json 格式不正确");
                }
                if ("input".equals(fieldName)) {
                    if (inputSeen) {
                        throw validationFailed("input: 字段重复");
                    }
                    inputSeen = true;
                    validateStringToken(valueToken, "input", "测试点输入");
                    writeTextField(parser, writer, true, maxTestcaseBytes);
                } else if ("output".equals(fieldName)) {
                    if (outputSeen) {
                        throw validationFailed("output: 字段重复");
                    }
                    outputSeen = true;
                    validateStringToken(valueToken, "output", "测试点输出");
                    writeTextField(parser, writer, false, maxTestcaseBytes);
                } else {
                    skipUnknownValue(parser, valueToken);
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT) {
                throw badArchive("testcases.json 格式不正确");
            }
            if (!inputSeen) {
                throw validationFailed("input: 测试点输入不能为 null");
            }
            if (!outputSeen) {
                throw validationFailed("output: 测试点输出不能为 null");
            }
            StagedTestcase staged = writer.finish();
            staging.register(staged);
            success = true;
        } catch (StagedTestcaseWriter.FieldTooLargeException ex) {
            throw badArchive(fieldTooLargeMessage(ex.input(), maxTestcaseBytes));
        } catch (StagedTestcaseWriter.StagingIOException ex) {
            throw new TestcaseRepositoryException("写入测试点 bundle 失败", ex);
        } catch (StreamConstraintsException ex) {
            throw badArchive("testcases.json 包含超过限制的字符串或结构");
        } finally {
            if (!success) {
                writer.abort();
            }
        }
    }

    private void writeTextField(JsonParser parser,
                                StagedTestcaseWriter writer,
                                boolean input,
                                int maxTestcaseBytes) {
        Consumer<java.io.Writer> content = out -> parser.readString(out);
        try {
            writer.writeField(input, content);
        } catch (StagedTestcaseWriter.FieldTooLargeException ex) {
            throw badArchive(fieldTooLargeMessage(input, maxTestcaseBytes));
        } catch (StagedTestcaseWriter.StagingIOException ex) {
            throw new TestcaseRepositoryException("写入测试点 bundle 失败", ex);
        } catch (StreamConstraintsException ex) {
            throw badArchive(fieldTooLargeMessage(input, maxTestcaseBytes));
        }
    }

    private static void validateStringToken(JsonToken token, String field, String label) {
        if (token == JsonToken.VALUE_NULL) {
            throw validationFailed(field + ": " + label + "不能为 null");
        }
        if (token != JsonToken.VALUE_STRING) {
            throw badArchive("testcases.json 的 " + field + " 必须是字符串");
        }
    }

    private static void skipUnknownValue(JsonParser parser, JsonToken token) {
        if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
            parser.skipChildren();
        }
    }

    private static void drain(Reader reader) throws IOException {
        char[] buffer = new char[8192];
        while (reader.read(buffer) >= 0) {
            // Drain to EOF so the ZIP entry CRC is checked.
        }
    }

    private static void drain(InputStream in) throws IOException {
        byte[] buffer = new byte[8192];
        while (in.read(buffer) >= 0) {
            // Drain to EOF so the ZIP entry CRC is checked.
        }
    }

    private static BusinessException badArchive(String message) {
        return BusinessException.of(ErrorCode.BAD_REQUEST, message);
    }

    private static BusinessException validationFailed(String message) {
        return BusinessException.of(ErrorCode.VALIDATION_FAILED, message);
    }

    private static String archiveTooLargeMessage(long maxBytes) {
        return "ZIP 包不能超过 " + maxBytes + " 字节";
    }

    private static String jsonTooLargeMessage(long maxBytes) {
        return "testcases.json 解压后不能超过 " + maxBytes + " 字节";
    }

    private static String fieldTooLargeMessage(boolean input, int maxBytes) {
        return (input ? "测试点输入" : "测试点输出") + "不能超过 " + maxBytes + " 字节";
    }

    private static BusinessException translateIOException(Throwable ex) {
        Throwable cause = findCause(ex, CharacterCodingException.class);
        if (cause != null) {
            return badArchive("testcases.json 必须是合法的 UTF-8 编码");
        }
        cause = findCause(ex, LimitExceededException.class);
        if (cause != null) {
            return badArchive(cause.getMessage());
        }
        cause = findCause(ex, ZipException.class);
        if (cause != null || ex instanceof ZipException) {
            return badArchive("ZIP 压缩包损坏或格式不正确");
        }
        return badArchive("testcases.json 格式不正确");
    }

    private static BusinessException translateJacksonReadException(StreamReadException ex) {
        Throwable cause = findCause(ex, CharacterCodingException.class);
        if (cause != null) {
            return badArchive("testcases.json 必须是合法的 UTF-8 编码");
        }
        cause = findCause(ex, LimitExceededException.class);
        if (cause != null) {
            return badArchive(cause.getMessage());
        }
        cause = findCause(ex, ZipException.class);
        if (cause != null) {
            return badArchive("ZIP 压缩包损坏或格式不正确");
        }
        return badArchive("testcases.json 格式不正确");
    }

    private static Throwable findCause(Throwable throwable, Class<? extends Throwable> type) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 32) {
            if (type.isInstance(current)) {
                return current;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return null;
    }

    private static final class LimitExceededException extends RuntimeException {

        private LimitExceededException(String message) {
            super(message, null, false, false);
        }
    }

    private static boolean hasValidEocd(byte[] tail) {
        for (int pos = tail.length - 22; pos >= 0; pos--) {
            if (tail[pos] != EOCD_SIGNATURE[0] || tail[pos + 1] != EOCD_SIGNATURE[1]
                    || tail[pos + 2] != EOCD_SIGNATURE[2] || tail[pos + 3] != EOCD_SIGNATURE[3]) {
                continue;
            }
            int commentLength = (tail[pos + 20] & 0xFF) | ((tail[pos + 21] & 0xFF) << 8);
            if (pos + 22 + commentLength == tail.length) {
                return true;
            }
        }
        // Some tools prepend data before the first local header; the central directory offsets
        // still leave the EOCD as the last record, covered by the loop above.
        return false;
    }

    private static final class LimitedInputStream extends FilterInputStream {

        private final long limit;
        private final String message;
        private final byte[] tail;
        private int tailLength;
        private long count;

        private LimitedInputStream(InputStream in, long limit, String message, boolean recordTail) {
            super(in);
            this.limit = limit;
            this.message = message;
            this.tail = recordTail ? new byte[MAX_EOCD_BYTES] : new byte[0];
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count++;
                checkLimit();
                if (tail.length > 0) {
                    remember((byte) value);
                }
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count += read;
                checkLimit();
                if (tail.length > 0) {
                    remember(buffer, offset, read);
                }
            }
            return read;
        }

        private void checkLimit() {
            if (count > limit) {
                throw new LimitExceededException(message);
            }
        }

        private void remember(byte value) {
            if (tailLength < tail.length) {
                tail[tailLength++] = value;
                return;
            }
            System.arraycopy(tail, 1, tail, 0, tail.length - 1);
            tail[tail.length - 1] = value;
        }

        private void remember(byte[] buffer, int offset, int length) {
            if (length >= tail.length) {
                System.arraycopy(buffer, offset + length - tail.length, tail, 0, tail.length);
                tailLength = tail.length;
                return;
            }
            if (tailLength + length <= tail.length) {
                System.arraycopy(buffer, offset, tail, tailLength, length);
                tailLength += length;
                return;
            }
            int drop = tailLength + length - tail.length;
            System.arraycopy(tail, drop, tail, 0, tailLength - drop);
            System.arraycopy(buffer, offset, tail, tailLength - drop, length);
            tailLength = tail.length;
        }

        private byte[] tail() {
            return tailLength == tail.length ? tail : Arrays.copyOf(tail, tailLength);
        }

        @Override
        public void close() {
            // The caller owns the underlying archive stream and the ZipInputStream.
        }
    }
}
