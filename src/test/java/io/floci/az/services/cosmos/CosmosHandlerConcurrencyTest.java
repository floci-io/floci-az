package io.floci.az.services.cosmos;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CosmosHandlerConcurrencyTest {

    private static final String DOCS = "dbs/db/colls/items/docs";
    private static final String MISSING_DOCS = "dbs/db/colls/missing/docs";
    private static final String PARTITION_KEY = "[\"p\"]";

    @Test
    @SuppressWarnings("unchecked")
    void clearAllWaitsForInFlightDocumentOperation() throws Exception {
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("cosmos")).thenReturn(store);
        CosmosHandler handler = new CosmosHandler(factory, mock(EmulatorConfig.class));

        CountDownLatch clearStarted = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> clear;
            // routeDocs uses this monitor for point mutations and transactional batches.
            synchronized (handler) {
                clear = executor.submit(() -> {
                    clearStarted.countDown();
                    handler.clear();
                });

                assertTrue(clearStarted.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> clear.get(200, TimeUnit.MILLISECONDS));
            }

            clear.get(5, TimeUnit.SECONDS);
            verify(store).clear();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void slowCreateBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"id\":\"slow\",\"pk\":\"p\",\"value\":2}", 201);
    }

    @Test
    void slowReplaceBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("PUT", DOCS + "/target",
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"id\":\"target\",\"pk\":\"p\",\"value\":2}", 200);
    }

    @Test
    void slowPatchBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("PATCH", DOCS + "/target",
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"operations\":[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]}", 200);
    }

    @Test
    void slowBatchBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY,
                        "x-ms-cosmos-is-batch-request", "true"),
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"batch-item\",\"pk\":\"p\",\"value\":2}}]",
                200);
    }

    @Test
    void slowQueryBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("POST", DOCS,
                Map.of("x-ms-documentdb-isquery", "True"),
                "{\"query\":\"SELECT * FROM c\"}", 200);
    }

    @Test
    void slowQueryPlanBodyDoesNotBlockConcurrentDocumentRead() throws Exception {
        assertSlowBodyDoesNotBlockRead("POST", DOCS,
                Map.of("x-ms-cosmos-is-query-plan-request", "True"),
                "{\"query\":\"SELECT VALUE COUNT(1) FROM c\"}", 200);
    }

    @Test
    void malformedUploadToMissingContainerReturnsNotFoundWithoutReadingBody() {
        CosmosHandler handler = handlerWithContainer();

        assertUnconsumedStatus(handler, "POST", MISSING_DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY), 404);
        assertUnconsumedStatus(handler, "PUT", MISSING_DOCS + "/one",
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY), 404);
        assertUnconsumedStatus(handler, "POST", MISSING_DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY,
                        "x-ms-cosmos-is-batch-request", "true"), 404);
        assertUnconsumedStatus(handler, "POST", MISSING_DOCS,
                Map.of("x-ms-documentdb-isquery", "True"), 404);
        assertUnconsumedStatus(handler, "POST", MISSING_DOCS,
                Map.of("x-ms-cosmos-is-query-plan-request", "True"), 404);
    }

    @Test
    void malformedPatchToMissingDocumentReturnsNotFoundWithoutReadingBody() {
        CosmosHandler handler = handlerWithContainer();

        assertUnconsumedStatus(handler, "PATCH", DOCS + "/missing",
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY), 404);
    }

    @Test
    void malformedPatchWithStaleEtagReturnsPreconditionFailedWithoutReadingBody() {
        CosmosHandler handler = handlerWithContainer();
        assertEquals(201, call(handler, "POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"id\":\"target\",\"pk\":\"p\",\"value\":1}").getStatus());

        assertUnconsumedStatus(handler, "PATCH", DOCS + "/target",
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY,
                        "If-Match", "\"stale\""), 412);
    }

    @Test
    void oversizedChunkedDocumentCreateRefusesWith413WithoutDrainingStream() {
        CosmosHandler handler = handlerWithContainer();
        AtomicLong bytesRead = new AtomicLong();
        AtomicBoolean closed = new AtomicBoolean();
        int totalSize = CosmosHandler.MAX_ITEM_BYTES + 1024 * 1024;
        InputStream stream = trackingOversizedJsonStream(
                "{\"id\":\"big\",\"pk\":\"p\",\"blob\":\"", "\"}", totalSize, bytesRead, closed);

        Response response = call(handler, "POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY), stream);

        assertEquals(413, response.getStatus());
        assertFalse(closed.get(), "refused upload stream must not be closed/drained");
        assertTrue(bytesRead.get() <= CosmosHandler.MAX_ITEM_BYTES + 1,
                "expected read to stop at limit + 1, read " + bytesRead.get());
    }

    @Test
    void oversizedChunkedJsonBatchRefusesWith413WithoutDrainingStream() {
        CosmosHandler handler = handlerWithContainer();
        AtomicLong bytesRead = new AtomicLong();
        AtomicBoolean closed = new AtomicBoolean();
        int totalSize = CosmosHandler.MAX_ITEM_BYTES + 1024 * 1024;
        InputStream stream = trackingOversizedJsonStream(
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"big\",\"pk\":\"p\",\"blob\":\"",
                "\"}}]", totalSize, bytesRead, closed);

        Response response = call(handler, "POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY,
                        "x-ms-cosmos-is-batch-request", "true"), stream);

        assertEquals(413, response.getStatus());
        assertFalse(closed.get(), "refused batch stream must not be closed/drained");
        assertTrue(bytesRead.get() <= CosmosHandler.MAX_ITEM_BYTES + 1,
                "expected batch read to stop at limit + 1, read " + bytesRead.get());
    }

    @Test
    void oversizedChunkedHybridRowBatchRefusesWith413WithoutDrainingStream() {
        CosmosHandler handler = handlerWithContainer();
        AtomicLong bytesRead = new AtomicLong();
        AtomicBoolean closed = new AtomicBoolean();
        // Starts with the HybridRow RecordIO segment header and streams past MAX_ITEM_BYTES without Content-Length.
        byte[] hybridHeader = {
            (byte) 0x81, (byte) 0xf0, (byte) 0xd8, (byte) 0xff, 0x7f, 0x01, 0x0a, 0x00, 0x00, 0x00
        };
        int totalSize = CosmosHandler.MAX_ITEM_BYTES + 1024 * 1024;
        InputStream stream = trackingOversizedBinaryStream(hybridHeader, totalSize, bytesRead, closed);

        Response response = call(handler, "POST", DOCS,
                Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY,
                        "x-ms-cosmos-is-batch-request", "true"), stream);

        assertEquals(413, response.getStatus());
        assertFalse(closed.get(), "refused HybridRow batch stream must not be closed/drained");
        assertTrue(bytesRead.get() <= CosmosHandler.MAX_ITEM_BYTES + 1,
                "expected HybridRow read to stop at limit + 1, read " + bytesRead.get());
    }

    @Test
    void oversizedChunkedQueryRefusesWith413WithoutDrainingStream() {
        CosmosHandler handler = handlerWithContainer();
        AtomicLong bytesRead = new AtomicLong();
        AtomicBoolean closed = new AtomicBoolean();
        int totalSize = CosmosHandler.MAX_QUERY_BODY_BYTES + 1024 * 1024;
        InputStream stream = trackingOversizedJsonStream(
                "{\"query\":\"SELECT * FROM c WHERE c.x = '", "'\"}", totalSize, bytesRead, closed);

        Response response = call(handler, "POST", DOCS,
                Map.of("x-ms-documentdb-isquery", "True"), stream);

        assertEquals(413, response.getStatus());
        assertFalse(closed.get(), "refused query stream must not be closed/drained");
        assertTrue(bytesRead.get() <= CosmosHandler.MAX_QUERY_BODY_BYTES + 1,
                "expected query read to stop at limit + 1, read " + bytesRead.get());
    }

    private static void assertUnconsumedStatus(CosmosHandler handler, String method, String path,
            Map<String, String> headers, int expectedStatus) {
        AtomicBoolean touched = new AtomicBoolean();
        InputStream unread = new InputStream() {
            @Override
            public int read() {
                touched.set(true);
                return '{';
            }
        };

        Response response = call(handler, method, path, headers, unread);

        assertEquals(expectedStatus, response.getStatus());
        assertFalse(touched.get(), "body stream should not be read when early check fails");
    }

    private static void assertSlowBodyDoesNotBlockRead(String method, String path, Map<String, String> headers,
            String body, int expectedStatus) throws Exception {
        CosmosHandler handler = handlerWithContainer();
        call(handler, "POST", DOCS, Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"id\":\"existing\",\"pk\":\"p\",\"value\":1}");
        call(handler, "POST", DOCS, Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY),
                "{\"id\":\"target\",\"pk\":\"p\",\"value\":1}");

        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InputStream slowStream = new PausedBodyStream(body, reading, release);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Response> slowWrite = executor.submit(
                    () -> call(handler, method, path, headers, slowStream));

            assertTrue(reading.await(5, TimeUnit.SECONDS), "slow request did not start reading its body");

            Future<Response> concurrentRead = executor.submit(
                    () -> call(handler, "GET", DOCS + "/existing",
                            Map.of("x-ms-documentdb-partitionkey", PARTITION_KEY), ""));

            Response readResponse = concurrentRead.get(2, TimeUnit.SECONDS);
            assertEquals(200, readResponse.getStatus());

            release.countDown();
            Response slowResponse = slowWrite.get(5, TimeUnit.SECONDS);
            assertEquals(expectedStatus, slowResponse.getStatus());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static InputStream trackingOversizedJsonStream(String prefix, String suffix, int totalLength,
            AtomicLong bytesRead, AtomicBoolean closed) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        int fillerLength = Math.max(0, totalLength - prefixBytes.length - suffixBytes.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(totalLength);
        out.writeBytes(prefixBytes);
        byte[] filler = new byte[fillerLength];
        Arrays.fill(filler, (byte) 'x');
        out.writeBytes(filler);
        out.writeBytes(suffixBytes);
        return trackingStream(out.toByteArray(), bytesRead, closed);
    }

    private static InputStream trackingOversizedBinaryStream(byte[] header, int totalLength,
            AtomicLong bytesRead, AtomicBoolean closed) {
        byte[] payload = new byte[totalLength];
        System.arraycopy(header, 0, payload, 0, header.length);
        return trackingStream(payload, bytesRead, closed);
    }

    private static InputStream trackingStream(byte[] data, AtomicLong bytesRead, AtomicBoolean closed) {
        return new FilterInputStream(new ByteArrayInputStream(data)) {
            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b >= 0) {
                    bytesRead.incrementAndGet();
                }
                return b;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int n = super.read(buffer, offset, length);
                if (n > 0) {
                    bytesRead.addAndGet(n);
                }
                return n;
            }

            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
    }

    private static CosmosHandler handlerWithContainer() {
        InMemoryStorage<String, StoredObject> store = new InMemoryStorage<>();
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("cosmos")).thenReturn(store);
        CosmosHandler handler = new CosmosHandler(factory, mock(EmulatorConfig.class));
        assertEquals(201, call(handler, "POST", "dbs", Map.of(), "{\"id\":\"db\"}").getStatus());
        assertEquals(201, call(handler, "POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"items\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}").getStatus());
        return handler;
    }

    private static Response call(CosmosHandler handler, String method, String path,
            Map<String, String> values, String body) {
        return call(handler, method, path, values,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static Response call(CosmosHandler handler, String method, String path,
            Map<String, String> values, InputStream bodyStream) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(values);
        HttpHeaders httpHeaders = mock(HttpHeaders.class);
        when(httpHeaders.getHeaderString(anyString())).thenAnswer(invocation -> headers.get(
                invocation.<String>getArgument(0)));
        return handler.handle(new AzureRequest(method, "acct", "cosmos", path, httpHeaders,
                bodyStream, Map.of(), null, false));
    }

    /** Delivers the first half of a JSON body, signals {@code reading}, and waits for {@code release}. */
    private static final class PausedBodyStream extends FilterInputStream {
        private final int pauseAfter;
        private final CountDownLatch reading;
        private final CountDownLatch release;
        private int readSoFar;
        private boolean paused;

        PausedBodyStream(String body, CountDownLatch reading, CountDownLatch release) {
            super(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            this.pauseAfter = Math.max(1, body.length() / 2);
            this.reading = reading;
            this.release = release;
        }

        @Override
        public int read() throws IOException {
            maybePause();
            int b = super.read();
            if (b >= 0) {
                readSoFar++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            maybePause();
            int allowed = paused ? length : Math.min(length, pauseAfter - readSoFar);
            int n = super.read(buffer, offset, allowed);
            if (n > 0) {
                readSoFar += n;
            }
            return n;
        }

        private void maybePause() throws IOException {
            if (!paused && readSoFar >= pauseAfter) {
                paused = true;
                reading.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting to release slow body");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting to release slow body", e);
                }
            }
        }
    }
}
