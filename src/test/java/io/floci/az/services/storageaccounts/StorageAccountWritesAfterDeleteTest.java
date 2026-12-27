package io.floci.az.services.storageaccounts;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.StoredObject;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.auth.AuthPipeline;
import io.floci.az.core.auth.StorageAccountGate;
import io.floci.az.core.auth.StorageAccountKeys;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.ScopeContext;
import io.floci.az.services.blob.BlobAccessGate;
import io.floci.az.services.blob.BlobLeaseService;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.services.blob.UserDelegationKeyService;
import io.floci.az.services.queue.QueueAccessGate;
import io.floci.az.services.queue.QueueServiceHandler;
import io.floci.az.services.table.TableAccessGate;
import io.floci.az.services.table.TableServiceHandler;
import io.floci.az.testing.LatchedInputStream;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Writes that race an ARM delete of their storage account, through the real delete and the real handlers. Latches hold
 * a write at a known point, so each order of events is the same on every run.
 */
@DisplayName("Storage accounts: a write that races the account's delete is swept or refused")
class StorageAccountWritesAfterDeleteTest {

    private static final String ACCOUNT = "raceacct";
    private static final String SUBSCRIPTION = "sub-race";
    private static final String GROUP = "rg-race";
    private static final String ACCOUNT_PATH = "subscriptions/" + SUBSCRIPTION + "/resourceGroups/" + GROUP
            + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final List<String> DATA_STORES = List.of("blob", "queue", "table");

    private static final String ACL = "<SignedIdentifiers><SignedIdentifier><Id>p1</Id><AccessPolicy>"
            + "<Start>2026-01-01T00:00:00Z</Start><Expiry>2027-01-01T00:00:00Z</Expiry><Permission>r</Permission>"
            + "</AccessPolicy></SignedIdentifier></SignedIdentifiers>";
    private static final String CORS = "<StorageServiceProperties><Cors><CorsRule>"
            + "<AllowedOrigins>http://app.test</AllowedOrigins><AllowedMethods>GET</AllowedMethods>"
            + "<AllowedHeaders>*</AllowedHeaders><ExposedHeaders>*</ExposedHeaders>"
            + "<MaxAgeInSeconds>5</MaxAgeInSeconds></CorsRule></Cors></StorageServiceProperties>";
    private static final String BATCH = "--batch_race\r\n"
            + "Content-Type: multipart/mixed; boundary=changeset_race\r\n\r\n"
            + "--changeset_race\r\n"
            + "Content-Type: application/http\r\nContent-Transfer-Encoding: binary\r\n\r\n"
            + "POST http://localhost:4577/" + ACCOUNT + "-table/rows HTTP/1.1\r\n"
            + "Content-Type: application/json\r\n\r\n"
            + "{\"PartitionKey\":\"p\",\"RowKey\":\"batched\"}\r\n"
            + "--changeset_race--\r\n"
            + "--batch_race--\r\n";

    /** One write per kind of critical section. A write without a body is held at the access check instead. */
    private enum Write {
        CREATE_CONTAINER("blob", "PUT", "late", Map.of("restype", "container"), Map.of(), null),
        SET_CONTAINER_ACL("blob", "PUT", "box", Map.of("restype", "container", "comp", "acl"), Map.of(), ACL),
        PUT_BLOB("blob", "PUT", "box/late.txt", Map.of(), Map.of("x-ms-blob-type", "BlockBlob"), "late"),
        PUT_BLOCK("blob", "PUT", "box/late.txt", Map.of("comp", "block", "blockid", "MDE="), Map.of(), "late"),
        SET_CORS("blob", "PUT", "", Map.of("restype", "service", "comp", "properties"), Map.of(), CORS),
        CREATE_FILESYSTEM("dfs", "PUT", "latefs", Map.of("resource", "filesystem"), Map.of(), null),
        CREATE_PATH("dfs", "PUT", "box/late-dir", Map.of("resource", "directory"), Map.of(), null),
        APPEND_DATA("dfs", "PATCH", "box/file", Map.of("action", "append", "position", "0"), Map.of(), "late"),
        CREATE_QUEUE("queue", "PUT", "late", Map.of(), Map.of(), null),
        SET_QUEUE_ACL("queue", "PUT", "jobs", Map.of("comp", "acl"), Map.of(), ACL),
        PUT_MESSAGE("queue", "POST", "jobs/messages", Map.of(), Map.of(),
                "<QueueMessage><MessageText>late</MessageText></QueueMessage>"),
        CREATE_TABLE("table", "POST", "Tables", Map.of(), Map.of(), "{\"TableName\":\"late\"}"),
        SET_TABLE_ACL("table", "PUT", "rows", Map.of("comp", "acl"), Map.of(), ACL),
        INSERT_ENTITY("table", "POST", "rows", Map.of(), Map.of(), "{\"PartitionKey\":\"p\",\"RowKey\":\"late\"}"),
        ENTITY_BATCH("table", "POST", "$batch", Map.of(),
                Map.of("Content-Type", "multipart/mixed; boundary=batch_race"), BATCH);

        private final String endpoint;
        private final String method;
        private final String path;
        private final Map<String, String> query;
        private final Map<String, String> headers;
        private final String body;

        Write(String endpoint, String method, String path, Map<String, String> query, Map<String, String> headers,
              String body) {
            this.endpoint = endpoint;
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
        }

        private String service() {
            return "dfs".equals(endpoint) ? "blob" : endpoint;
        }

        private byte[] bytes() {
            return body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        }

        private AzureRequest request(InputStream stream) {
            return new AzureRequest(method, ACCOUNT, service(), path, new SyntheticHttpHeaders(headers), stream,
                    query, Map.of(), null, false, ACCOUNT + "." + endpoint + ".core.windows.net");
        }
    }

    /** A point a thread waits at: it signals that it got there, then waits for the test. */
    private static final class Hold {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile Thread holder;

        private void stop() {
            holder = Thread.currentThread();
            reached.countDown();
            await(released, "the test never released the held thread");
        }

        private void awaitReached() {
            await(reached, "the write never got to the point it is held at");
        }

        private void release() {
            released.countDown();
        }
    }

    /** A store whose next put runs a hook first, outside the store's own monitor. */
    private static final class HookedStorage extends InMemoryStorage<String, StoredObject> {
        private final AtomicReference<Runnable> beforeNextPut = new AtomicReference<>();

        @Override
        public void put(String key, StoredObject value) {
            Runnable hook = beforeNextPut.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            super.put(key, value);
        }
    }

    /** A gate whose next yes runs a hook before the write goes on. */
    private static final class HookedGate extends StorageAccountGate {
        private final AtomicReference<Runnable> afterNextAdmitted = new AtomicReference<>();

        private HookedGate(StorageFactory factory) {
            super(factory);
        }

        @Override
        public boolean admits(Admission admission) {
            boolean admitted = super.admits(admission);
            Runnable hook = admitted ? afterNextAdmitted.getAndSet(null) : null;
            if (hook != null) {
                hook.run();
            }
            return admitted;
        }
    }

    private final Map<String, HookedStorage> stores = new ConcurrentHashMap<>();
    /** Holds the next request at the first question it asks an access check, which is before any storage lock. */
    private final AtomicReference<Hold> atAccessCheck = new AtomicReference<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();

    private HookedGate gate;
    private Map<String, AzureServiceHandler> handlers;
    private StorageAccountArmService arm;

    @BeforeEach
    void start() {
        startEmulator();
        assertEquals(200, putAccount("{\"location\":\"eastus\"}").getStatus());
        createParents();
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void everyWriteGoesThroughWhileTheAccountExists(Write write) throws Exception {
        assertSucceeded(send(write, null).get(5, TimeUnit.SECONDS));
    }

    /** The delete finishes while the write is held, so a client slow to send its body does not stall it either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteHeldBeforeItsLockIsRefusedOnceTheAccountIsDeleted(Write write) throws Exception {
        Hold hold = new Hold();
        Future<Response> pending = send(write, hold);
        hold.awaitReached();

        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());
        hold.release();

        assertRefused(pending.get(5, TimeUnit.SECONDS));
        assertEquals(Map.of(), accountData());
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteHeldAcrossADeleteAndARecreateDoesNotReachTheNewAccount(Write write) throws Exception {
        Hold hold = new Hold();
        Future<Response> pending = send(write, hold);
        hold.awaitReached();

        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());
        assertEquals(200, putAccount("{\"location\":\"eastus\"}").getStatus());
        createParents();
        Map<String, StoredObject> recreated = accountData();
        hold.release();

        assertRefused(pending.get(5, TimeUnit.SECONDS));
        assertEquals(recreated, accountData());
    }

    /** The write is storing its data when the account closes: the sweep waits for it and takes it. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteHeldInsideItsLockWhenTheDeleteStartsIsSwept(Write write) throws Exception {
        Hold hold = new Hold();
        store(write.service()).beforeNextPut.set(hold::stop);

        assertSweptAfterTheDeleteWaitsForIt(send(write, null), hold);
    }

    /** The write was just let through, so the gate must have been asked inside the lock for the sweep to wait. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteTheGateJustLetThroughWhenTheDeleteStartsIsSwept(Write write) throws Exception {
        Hold hold = new Hold();
        gate.afterNextAdmitted.set(hold::stop);

        assertSweptAfterTheDeleteWaitsForIt(send(write, null), hold);
    }

    private void assertSweptAfterTheDeleteWaitsForIt(Future<Response> pending, Hold hold) throws Exception {
        hold.awaitReached();
        AtomicReference<Thread> deleter = new AtomicReference<>();
        Future<Response> delete = threads.submit(() -> {
            deleter.set(Thread.currentThread());
            return arm("DELETE", ACCOUNT_PATH, "");
        });

        boolean waits = waitsForTheHeldWrite(delete, deleter, hold);
        hold.release();

        assertSucceeded(pending.get(5, TimeUnit.SECONDS));
        assertEquals(200, delete.get(5, TimeUnit.SECONDS).getStatus());
        assertTrue(waits, "the delete did not wait for the write's lock");
        assertEquals(Map.of(), accountData());
    }

    /** Polls until the delete is blocked on a lock the held write owns, or is over without having been. */
    private static boolean waitsForTheHeldWrite(Future<Response> delete, AtomicReference<Thread> deleter, Hold hold) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!delete.isDone() && System.nanoTime() < deadline) {
            if (blockedOn(deleter.get(), hold.holder)) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private static boolean blockedOn(Thread waiting, Thread owner) {
        if (waiting == null) {
            return false;
        }
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiting.threadId());
        return info != null && info.getLockOwnerId() == owner.threadId();
    }

    /** Get Messages hides what it returns, so a stale one would take a message away from the new account's clients. */
    @Test
    void aReceiveHeldAcrossADeleteAndARecreateLeavesTheNewMessageVisible() throws Exception {
        Hold hold = new Hold();
        Future<Response> pending = getMessagesHeldAtTheAccessCheck(Map.of(), hold);
        Map<String, StoredObject> recreated = recreateAccountWithAMessage();
        hold.release();

        assertRefused(pending.get(5, TimeUnit.SECONDS));
        // The same data means the same _visibleAt: the message is not hidden and its pop receipt still holds.
        assertEquals(recreated, accountData());
        assertEquals("0", onlyMessage().metadata().get("DequeueCount"));
    }

    @Test
    void aPeekHeldAcrossADeleteAndARecreateIsServedAndChangesNothing() throws Exception {
        Hold hold = new Hold();
        Future<Response> pending = getMessagesHeldAtTheAccessCheck(Map.of("peekonly", "true"), hold);
        Map<String, StoredObject> recreated = recreateAccountWithAMessage();
        hold.release();

        assertSucceeded(pending.get(5, TimeUnit.SECONDS));
        assertEquals(recreated, accountData());
    }

    /** The receive was just let through, so the gate must have been asked inside the lock for the sweep to wait. */
    @Test
    void aReceiveTheGateJustLetThroughWhenTheDeleteStartsIsSwept() throws Exception {
        putMessage();
        Hold hold = new Hold();
        gate.afterNextAdmitted.set(hold::stop);

        assertSweptAfterTheDeleteWaitsForIt(
                threads.submit(() -> handle("queue", "GET", "jobs/messages", Map.of(), Map.of(), "")), hold);
    }

    private Future<Response> getMessagesHeldAtTheAccessCheck(Map<String, String> query, Hold hold) {
        atAccessCheck.set(hold);
        Future<Response> pending = threads.submit(
                () -> handle("queue", "GET", "jobs/messages", query, Map.of(), ""));
        hold.awaitReached();
        return pending;
    }

    private Map<String, StoredObject> recreateAccountWithAMessage() {
        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());
        assertEquals(200, putAccount("{\"location\":\"eastus\"}").getStatus());
        createParents();
        putMessage();
        return accountData();
    }

    private void putMessage() {
        assertSucceeded(handle("queue", "POST", "jobs/messages", Map.of(), Map.of(),
                "<QueueMessage><MessageText>new</MessageText></QueueMessage>"));
    }

    private StoredObject onlyMessage() {
        List<StoredObject> messages = store("queue").scan(key -> key.startsWith(ACCOUNT + "/jobs/"));
        assertEquals(1, messages.size());
        return messages.getFirst();
    }

    @Test
    void anArmContainerPutHeldAcrossADeleteAndARecreateDoesNotReachTheNewAccount() throws Exception {
        assertArmChildPutIsRefusedAcrossARecreate("/blobServices/default/containers/late");
    }

    @Test
    void anArmQueuePutHeldAcrossADeleteAndARecreateDoesNotReachTheNewAccount() throws Exception {
        assertArmChildPutIsRefusedAcrossARecreate("/queueServices/default/queues/late");
    }

    @Test
    void aDeadLetterBlobIsNotWrittenToAClosedAccount() {
        BlobServiceHandler blobs = (BlobServiceHandler) handlers.get("blob");
        assertTrue(blobs.putBlockBlob(ACCOUNT, "box", "before", new byte[0], "application/json"));
        Map<String, StoredObject> before = accountData();

        gate.close(ACCOUNT);

        assertFalse(blobs.putBlockBlob(ACCOUNT, "box", "after", new byte[0], "application/json"));
        assertEquals(before, accountData());
    }

    /** The reset clears one bean after another, so a delete can still find the account after the gate was cleared. */
    @Test
    void aDeleteBetweenTheTwoHalvesOfAResetLeavesNoNameClosed() throws Exception {
        gate.clear();
        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());
        arm.clear();

        assertSucceeded(send(Write.CREATE_CONTAINER, null).get(5, TimeUnit.SECONDS));
    }

    @Test
    void aDeletedAccountStillRefusesWritesAfterARestart() throws Exception {
        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());

        startEmulator();

        assertRefused(send(Write.CREATE_CONTAINER, null).get(5, TimeUnit.SECONDS));
        assertEquals(200, putAccount("{\"location\":\"eastus\"}").getStatus());
        assertSucceeded(send(Write.CREATE_CONTAINER, null).get(5, TimeUnit.SECONDS));
    }

    /** What a crash leaves when only one of the two stores was written: the account's record and its closed mark. */
    @Test
    void anAccountThatStillHasItsRecordTakesWritesAfterARestart() throws Exception {
        gate.close(ACCOUNT);

        startEmulator();

        assertSucceeded(send(Write.CREATE_CONTAINER, null).get(5, TimeUnit.SECONDS));
    }

    private void assertArmChildPutIsRefusedAcrossARecreate(String child) throws Exception {
        Hold hold = new Hold();
        atAccessCheck.set(hold);
        Future<Response> pending = threads.submit(() -> arm("PUT", ACCOUNT_PATH + child, "{}"));
        hold.awaitReached();

        assertEquals(200, arm("DELETE", ACCOUNT_PATH, "").getStatus());
        assertEquals(200, putAccount("{\"location\":\"eastus\"}").getStatus());
        hold.release();

        assertEquals(404, pending.get(5, TimeUnit.SECONDS).getStatus());
        assertEquals(Map.of(), accountData());
    }

    /** Builds the beans over {@link #stores}, as a start of the emulator does; a second call is a restart. */
    private void startEmulator() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create(anyString())).thenAnswer(call -> store(call.getArgument(0)));
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        gate = new HookedGate(factory);
        BlobServiceHandler blobs = new BlobServiceHandler(factory, config, mock(UserDelegationKeyService.class),
                mock(StorageSasAuthorization.class), new BlobLeaseService(), accessCheck(BlobAccessGate.class),
                mock(AuthPipeline.class), gate);
        QueueServiceHandler queues = new QueueServiceHandler(factory, config, accessCheck(QueueAccessGate.class), gate);
        TableServiceHandler tables = new TableServiceHandler(factory, config, accessCheck(TableAccessGate.class), gate);
        handlers = Map.of("blob", blobs, "queue", queues, "table", tables);
        arm = new StorageAccountArmService(factory, accessCheck(GlobalNameRegistry.class), config, blobs, queues,
                tables, mock(CloudDefaults.class), mock(StorageAccountKeys.class), gate);
        arm.restoreHierarchicalNamespaces(null);
    }

    /** A collaborator that refuses nothing, and holds the first request that asks it while a hold is set. */
    private <T> T accessCheck(Class<T> type) {
        return mock(type, invocation -> {
            if (Optional.class.equals(invocation.getMethod().getReturnType())) {
                holdAtAccessCheck();
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
    }

    private void holdAtAccessCheck() {
        Hold hold = atAccessCheck.getAndSet(null);
        if (hold != null) {
            hold.stop();
        }
    }

    private HookedStorage store(String name) {
        return stores.computeIfAbsent(name, ignored -> new HookedStorage());
    }

    /** What the writes in {@link Write} need to exist: a container with a file, a queue and a table. */
    private void createParents() {
        assertSucceeded(handle("blob", "PUT", "box", Map.of("restype", "container"), Map.of(), ""));
        assertSucceeded(handle("blob", "PUT", "box/file", Map.of(), Map.of("x-ms-blob-type", "BlockBlob"), ""));
        assertSucceeded(handle("queue", "PUT", "jobs", Map.of(), Map.of(), ""));
        assertSucceeded(handle("table", "POST", "Tables", Map.of(), Map.of(), "{\"TableName\":\"rows\"}"));
    }

    private Response handle(String service, String method, String path, Map<String, String> query,
                            Map<String, String> headers, String body) {
        return handlers.get(service).handle(new AzureRequest(method, ACCOUNT, service, path,
                new SyntheticHttpHeaders(headers), stream(body), query, null, false));
    }

    /** Sends the write on its own thread, held at {@code hold} before it takes its lock unless that is null. */
    private Future<Response> send(Write write, Hold hold) {
        AzureRequest request = write.request(heldBody(write, hold));
        if (write.body == null) {
            atAccessCheck.set(hold);
        }
        return threads.submit(() -> handlers.get(write.service()).handle(request));
    }

    private static InputStream heldBody(Write write, Hold hold) {
        if (hold == null || write.body == null) {
            return new ByteArrayInputStream(write.bytes());
        }
        return new LatchedInputStream(write.bytes(), hold.reached, hold.released);
    }

    private Response putAccount(String body) {
        return arm("PUT", ACCOUNT_PATH, body);
    }

    private Response arm(String method, String path, String body) {
        AzureRequest request = new AzureRequest(method, "arm", "arm", path, new SyntheticHttpHeaders(Map.of()),
                stream(body), Map.of(), null, false)
                .withScope(new ScopeContext(CloudCatalog.forNameOrPublic(null), null, SUBSCRIPTION, GROUP, null, null));
        return arm.handleArm(request, path, method, SUBSCRIPTION);
    }

    private static InputStream stream(String body) {
        return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
    }

    /** Everything the three data planes hold for the account. */
    private Map<String, StoredObject> accountData() {
        Map<String, StoredObject> data = new HashMap<>();
        for (String name : DATA_STORES) {
            HookedStorage store = store(name);
            store.keys().stream()
                    .filter(key -> key.contains(ACCOUNT + "/"))
                    .forEach(key -> data.put(name + ":" + key, store.get(key).orElseThrow()));
        }
        return data;
    }

    private static void assertSucceeded(Response response) {
        assertEquals(2, response.getStatus() / 100, () -> response.getStatus() + " " + response.getEntity());
    }

    private static void assertRefused(Response response) {
        assertEquals(404, response.getStatus(), () -> String.valueOf(response.getEntity()));
        assertEquals("ResourceNotFound", response.getHeaderString("x-ms-error-code"));
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(message, e);
        }
    }
}
