package io.floci.az.testing;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A body that signals its first read, then holds it until the test releases it. */
public final class LatchedInputStream extends InputStream {

    private final ByteArrayInputStream delegate;
    private final CountDownLatch started;
    private final CountDownLatch release;

    public LatchedInputStream(byte[] bytes, CountDownLatch started, CountDownLatch release) {
        this.delegate = new ByteArrayInputStream(bytes);
        this.started = started;
        this.release = release;
    }

    @Override
    public int read() throws IOException {
        awaitRelease();
        return delegate.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        awaitRelease();
        return delegate.read(buffer, offset, length);
    }

    private void awaitRelease() throws IOException {
        started.countDown();
        try {
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IOException("the test never released the body");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while holding the body");
        }
    }
}
