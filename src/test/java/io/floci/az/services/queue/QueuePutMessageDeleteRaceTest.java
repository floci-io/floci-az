package io.floci.az.services.queue;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Put Message checks the queue, then reads the body, then writes the message. A Delete Queue that lands while the
 * body is still being read must not leave the message behind, where it would reappear in a recreated queue.
 */
class QueuePutMessageDeleteRaceTest {

    private static final String ACCOUNT = "raceacct";
    private static final String QUEUE = "racequeue";
    private static final String BODY = "<QueueMessage><MessageText>orphan</MessageText></QueueMessage>";

    @Test
    void aMessageWhoseQueueIsDeletedWhileItsBodyIsReadIsRejectedAndNotStored() throws Exception {
        assertDeleteDuringBodyReadLeavesNoMessage(handler -> handler.handle(request("DELETE", QUEUE, null)));
    }

    @Test
    void aMessageWhoseAccountIsDeletedWhileItsBodyIsReadIsRejectedAndNotStored() throws Exception {
        assertDeleteDuringBodyReadLeavesNoMessage(handler -> handler.deleteQueues(ACCOUNT));
    }

    private static void assertDeleteDuringBodyReadLeavesNoMessage(Consumer<QueueServiceHandler> delete)
            throws Exception {
        InMemoryStorage<String, StoredObject> store = new InMemoryStorage<>();
        QueueServiceHandler handler = handler(store);
        assertEquals(Response.Status.CREATED.getStatusCode(), handler.handle(request("PUT", QUEUE, null)).getStatus());

        CountDownLatch bodyReadStarted = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        InputStream body = new LatchedInputStream(BODY.getBytes(StandardCharsets.UTF_8), bodyReadStarted, releaseBody);

        ExecutorService sender = Executors.newSingleThreadExecutor();
        try {
            Future<Response> send = sender.submit(() -> handler.handle(request("POST", QUEUE + "/messages", body)));
            assertTrue(bodyReadStarted.await(5, TimeUnit.SECONDS), "the send never reached its body");

            delete.accept(handler);
            releaseBody.countDown();

            assertEquals(Response.Status.NOT_FOUND.getStatusCode(), send.get(5, TimeUnit.SECONDS).getStatus());
        } finally {
            releaseBody.countDown();
            sender.shutdownNow();
        }

        assertEquals(List.of(), messageKeys(store));
        // A queue recreated under the same name starts empty rather than serving the rejected message.
        assertEquals(Response.Status.CREATED.getStatusCode(), handler.handle(request("PUT", QUEUE, null)).getStatus());
        assertEquals(List.of(), messageKeys(store));
    }

    private static List<String> messageKeys(InMemoryStorage<String, StoredObject> store) {
        String prefix = ACCOUNT + "/" + QUEUE + "/";
        return store.keys().stream().filter(k -> k.startsWith(prefix)).toList();
    }

    private static QueueServiceHandler handler(InMemoryStorage<String, StoredObject> store) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("queue")).thenReturn(store);
        // Mockito answers the gate's Optional with empty, so no request is refused.
        return new QueueServiceHandler(storageFactory, mock(EmulatorConfig.class), mock(QueueAccessGate.class));
    }

    private static AzureRequest request(String method, String path, InputStream body) {
        HttpHeaders headers = mock(HttpHeaders.class);
        // Create Queue reads its metadata from the header map, which a bare mock answers with null.
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        return new AzureRequest(method, ACCOUNT, "queue", path, headers, body, Map.of(), null, false);
    }

    /** A body that signals its first read, then holds it until the test releases it. */
    private static final class LatchedInputStream extends InputStream {
        private final ByteArrayInputStream delegate;
        private final CountDownLatch started;
        private final CountDownLatch release;

        LatchedInputStream(byte[] bytes, CountDownLatch started, CountDownLatch release) {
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
}
