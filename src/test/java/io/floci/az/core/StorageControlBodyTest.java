package io.floci.az.core;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StorageControlBodyTest {

    private static final int LIMIT = 10;

    @Test
    void aBodyOfExactlyTheLimitIsReturnedWhole() throws IOException {
        byte[] body = new byte[LIMIT];
        body[LIMIT - 1] = 1;

        assertArrayEquals(body, StorageControlBody.read(request("10", new ByteArrayInputStream(body)), LIMIT));
    }

    @Test
    void aMissingBodyIsEmpty() throws IOException {
        assertEquals(0, StorageControlBody.read(request(null, null), LIMIT).length);
    }

    @Test
    void aDeclaredLengthOverTheLimitIsRefusedWithoutReading() {
        TrackedStream body = new TrackedStream(100);

        assertThrows(StorageControlBody.TooLargeException.class,
                () -> StorageControlBody.read(request("11", body), LIMIT));

        assertEquals(0, body.read);
        assertFalse(body.closed);
    }

    @Test
    void aBodyWithoutALengthIsReadNoFurtherThanOneBytePastTheLimit() {
        assertReadIsBounded(null);
    }

    @Test
    void aLengthThatUnderstatesTheBodyDoesNotLiftTheLimit() {
        assertReadIsBounded("5");
    }

    @Test
    void aLengthThatIsNotANumberDoesNotLiftTheLimit() {
        assertReadIsBounded("many");
    }

    private static void assertReadIsBounded(String contentLength) {
        TrackedStream body = new TrackedStream(1_000_000);

        assertThrows(StorageControlBody.TooLargeException.class,
                () -> StorageControlBody.read(request(contentLength, body), LIMIT));

        assertEquals(LIMIT + 1, body.read);
        assertFalse(body.closed);
    }

    private static AzureRequest request(String contentLength, InputStream body) {
        Map<String, String> headers = contentLength == null ? Map.of() : Map.of("Content-Length", contentLength);
        return new AzureRequest("PUT", "acct", "blob", "c", new SyntheticHttpHeaders(headers), body,
                Map.of(), null, false);
    }

    /** Zeros up to a size, counting the bytes handed out. */
    private static final class TrackedStream extends InputStream {
        private final int size;
        private int read;
        private boolean closed;

        TrackedStream(int size) {
            this.size = size;
        }

        @Override
        public int read() {
            if (read == size) {
                return -1;
            }
            read++;
            return 0;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
