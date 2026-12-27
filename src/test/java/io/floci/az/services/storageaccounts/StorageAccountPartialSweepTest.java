package io.floci.az.services.storageaccounts;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.auth.AuthPipeline;
import io.floci.az.core.auth.StorageAccountGates;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.services.blob.BlobAccessGate;
import io.floci.az.services.blob.BlobLeaseService;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.services.blob.UserDelegationKeyService;
import io.floci.az.services.queue.QueueAccessGate;
import io.floci.az.services.queue.QueueServiceHandler;
import io.floci.az.services.table.TableAccessGate;
import io.floci.az.services.table.TableServiceHandler;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * An account delete sweeps each container, queue and table with its contents. A sweep that throws partway leaves the
 * ARM account for a retry, and the retry finds what to sweep through the parent records. So a parent's record must
 * outlive its contents: otherwise the retry skips it, answers 200, and a recreated account serves the old data.
 */
class StorageAccountPartialSweepTest {

    private static final String ACCOUNT = "sweepacct";
    private static final String RECORD_PREFIX = "__ns__:" + ACCOUNT + "/";

    @Test
    void aContainerSweepThatFailsOnABlobKeepsTheContainerForTheRetry() {
        StorageBackend<String, StoredObject> store = store();
        BlobServiceHandler blobs = new BlobServiceHandler(factory("blob", store), mock(EmulatorConfig.class),
                mock(UserDelegationKeyService.class), mock(StorageSasAuthorization.class), new BlobLeaseService(),
                mock(BlobAccessGate.class), mock(AuthPipeline.class), StorageAccountGates.open());

        assertRetrySweepsEverything(store, "logs", "/a.txt", () -> blobs.deleteContainers(ACCOUNT));
    }

    @Test
    void aQueueSweepThatFailsOnAMessageKeepsTheQueueForTheRetry() {
        StorageBackend<String, StoredObject> store = store();
        QueueServiceHandler queues = new QueueServiceHandler(factory("queue", store), mock(EmulatorConfig.class),
                mock(QueueAccessGate.class), StorageAccountGates.open());

        assertRetrySweepsEverything(store, "jobs", "/0000000000001-000000000001-id", () -> queues.deleteQueues(ACCOUNT));
    }

    @Test
    void aTableSweepThatFailsOnAnEntityKeepsTheTableForTheRetry() {
        StorageBackend<String, StoredObject> store = store();
        TableServiceHandler tables = new TableServiceHandler(factory("table", store), mock(EmulatorConfig.class),
                mock(TableAccessGate.class), StorageAccountGates.open());

        assertRetrySweepsEverything(store, "rows", "/pk/rk", () -> tables.deleteTables(ACCOUNT));
    }

    private static void assertRetrySweepsEverything(StorageBackend<String, StoredObject> store, String parent,
                                                    String contentSuffix, Runnable sweep) {
        String record = RECORD_PREFIX + parent;
        String content = ACCOUNT + "/" + parent + contentSuffix;
        store.put(record, object());
        store.put(content, object());
        doThrow(new IllegalStateException("store delete failed")).doCallRealMethod().when(store).delete(content);

        assertThrows(IllegalStateException.class, sweep::run);
        assertEquals(List.of(record, content), accountKeys(store));

        sweep.run();
        assertEquals(List.of(), accountKeys(store));
    }

    private static List<String> accountKeys(StorageBackend<String, StoredObject> store) {
        return store.keys().stream()
                .filter(k -> k.startsWith(RECORD_PREFIX) || k.startsWith(ACCOUNT + "/"))
                .sorted()
                .toList();
    }

    /**
     * Keys come back sorted, so a parent record ({@code __ns__:...}) comes before its contents: the order in which a
     * sweep that deletes the record first would lose it.
     */
    @SuppressWarnings("unchecked")
    private static StorageBackend<String, StoredObject> store() {
        StorageBackend<String, StoredObject> store = spy(InMemoryStorage.class);
        doAnswer(invocation -> new TreeSet<>((Set<String>) invocation.callRealMethod())).when(store).keys();
        return store;
    }

    private static StorageFactory factory(String name, StorageBackend<String, StoredObject> store) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create(name)).thenReturn(store);
        return factory;
    }

    private static StoredObject object() {
        return new StoredObject("", new byte[0], Map.of(), Instant.now(), "");
    }
}
