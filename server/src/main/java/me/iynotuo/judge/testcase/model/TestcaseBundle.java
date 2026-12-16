package me.iynotuo.judge.testcase.model;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/**
 * An open stream for one test case ZIP. The caller must close it.
 */
public record TestcaseBundle(InputStream stream, String sha256, long size) implements Closeable {

    @Override
    public void close() throws IOException {
        stream.close();
    }
}
