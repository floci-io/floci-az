package io.floci.az.services.sql;

import io.floci.az.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SqlProvisioningServiceTest {

    private SqlProvisioningService service;

    @AfterEach
    void shutdown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void provisionsOutsideCallerAndReusesActiveOperation() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(manager.startServer(any())).thenAnswer(invocation -> {
            SqlState.SqlServerEntry desired = invocation.getArgument(0);
            started.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test timed out waiting to release provisioning");
            }
            return desired.withContainer("container-id", 14330, "localhost");
        });
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("async-server");
        state.putServer(desired);

        SqlProvisioningService.SqlProvisioningOperation operation = service.begin(desired);

        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals("InProgress", operation.status());
        assertEquals(operation.id(), service.begin(desired).id());
        assertEquals("Creating", state.getServer("async-server").orElseThrow().provisioningState());

        release.countDown();
        SqlProvisioningService.SqlProvisioningOperation completed =
            awaitTerminal(operation.id(), Duration.ofSeconds(5));
        assertEquals("Succeeded", completed.status());
        assertNotNull(completed.endTime());
        assertEquals("Ready", state.getServer("async-server").orElseThrow().provisioningState());
        assertTrue(state.databaseExists("async-server", "master"));
        verify(manager).startServer(desired);
    }

    @Test
    void theDatabasesInStateAreCreatedBeforeTheOperationSucceeds() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation ->
            ((SqlState.SqlServerEntry) invocation.getArgument(0)).withContainer("container-id", 14330, "localhost"));
        doThrow(new SqlServerManager.SqlStartupException("ContainerStartFailed", "refused"))
            .when(manager).createDatabase(any(), eq("broken"));
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("replay-server");
        state.putServer(desired);
        state.putDatabase("replay-server", SqlState.SqlDatabaseEntry.create("appdb", "replay-server",
            null, null, null));
        state.putDatabase("replay-server", SqlState.SqlDatabaseEntry.create("broken", "replay-server",
            null, null, null));

        SqlProvisioningService.SqlProvisioningOperation completed =
            awaitTerminal(service.begin(desired).id(), Duration.ofSeconds(5));

        assertEquals("Succeeded", completed.status());
        verify(manager).createDatabase(any(), eq("appdb"));
        // Retried once before Ready, then its record goes: ARM never lists a database SQL Server does not have.
        verify(manager, times(2)).createDatabase(any(), eq("broken"));
        assertTrue(state.databaseExists("replay-server", "appdb"));
        assertFalse(state.databaseExists("replay-server", "broken"));
    }

    @Test
    void aDatabaseDeletedWhileTheFirstPassRunsIsDroppedBeforeReady() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation ->
            ((SqlState.SqlServerEntry) invocation.getArgument(0)).withContainer("container-id", 14330, "localhost"));
        doAnswer(invocation -> {
            // A DELETE while the first pass runs finds the server not Ready and only removes the record.
            state.removeDatabase("dropped-server", "gone");
            return null;
        }).when(manager).createDatabase(any(), eq("gone"));
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("dropped-server");
        state.putServer(desired);
        state.putDatabase("dropped-server", SqlState.SqlDatabaseEntry.create("gone", "dropped-server",
            null, null, null));

        assertEquals("Succeeded", awaitTerminal(service.begin(desired).id(), Duration.ofSeconds(5)).status());

        verify(manager).dropDatabase(any(), eq("gone"));
        assertFalse(state.databaseExists("dropped-server", "gone"));
    }

    @Test
    void aDatabaseWriteWaitsForTheEndOfProvisioning() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation ->
            ((SqlState.SqlServerEntry) invocation.getArgument(0)).withContainer("container-id", 14330, "localhost"));
        CountDownLatch lastPass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            lastPass.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(manager).createDatabase(any(), eq("held"));
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("locked-server");
        state.putServer(desired);
        state.putDatabase("locked-server", SqlState.SqlDatabaseEntry.create("held-trigger", "locked-server",
            null, null, null));
        // Stored after the first pass would see it: the last pass, under the lock, creates it.
        doAnswer(invocation -> {
            state.putDatabase("locked-server", SqlState.SqlDatabaseEntry.create("held", "locked-server",
                null, null, null));
            throw new SqlServerManager.SqlStartupException("ContainerStartFailed", "not yet");
        }).doNothing().when(manager).createDatabase(any(), eq("held-trigger"));

        String operationId = service.begin(desired).id();
        assertTrue(lastPass.await(5, TimeUnit.SECONDS), "the last pass never began");
        CompletableFuture<Boolean> writer = CompletableFuture.supplyAsync(() -> {
            synchronized (service.serverLock("LOCKED-SERVER")) {
                return "Ready".equals(state.getServer("locked-server").orElseThrow().provisioningState());
            }
        });
        assertThrows(TimeoutException.class, () -> writer.get(300, TimeUnit.MILLISECONDS),
            "a database write must wait while the last pass holds the server's lock");

        release.countDown();
        assertEquals("Succeeded", awaitTerminal(operationId, Duration.ofSeconds(5)).status());
        assertTrue(writer.get(5, TimeUnit.SECONDS), "the write that waited sees the server Ready");
    }

    @Test
    void storedDatabasesExistBeforeTheServerIsReadyAndOnesStoredMeanwhileFollow() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation ->
            ((SqlState.SqlServerEntry) invocation.getArgument(0)).withContainer("container-id", 14330, "localhost"));
        List<String> stateWhenCreated = new ArrayList<>();
        doAnswer(invocation -> {
            String name = invocation.getArgument(1);
            stateWhenCreated.add(name + ":" + state.getServer("ordered-server").orElseThrow().provisioningState());
            if (name.equals("appdb")) {
                // A database PUT while the first pass runs finds the server not Ready and only stores it.
                state.putDatabase("ordered-server", SqlState.SqlDatabaseEntry.create("late", "ordered-server",
                    null, null, null));
            }
            return null;
        }).when(manager).createDatabase(any(), any());
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("ordered-server");
        state.putServer(desired);
        state.putDatabase("ordered-server", SqlState.SqlDatabaseEntry.create("appdb", "ordered-server",
            null, null, null));

        assertEquals("Succeeded", awaitTerminal(service.begin(desired).id(), Duration.ofSeconds(5)).status());

        assertTrue(stateWhenCreated.contains("appdb:Creating"), "created before Ready: " + stateWhenCreated);
        assertTrue(stateWhenCreated.stream().anyMatch(entry -> entry.startsWith("late:")),
            "a database stored during the first pass is created too: " + stateWhenCreated);
        assertEquals(1, stateWhenCreated.stream().filter(entry -> entry.startsWith("appdb:")).count());
    }

    @Test
    void preservesFailedResourceAndOperation() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenThrow(new IllegalStateException("engine unavailable"));
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("failed-server");
        state.putServer(desired);

        SqlProvisioningService.SqlProvisioningOperation operation = service.begin(desired);
        SqlProvisioningService.SqlProvisioningOperation completed =
            awaitTerminal(operation.id(), Duration.ofSeconds(5));

        assertEquals("Failed", completed.status());
        assertEquals("ContainerStartFailed", completed.errorCode());
        assertEquals("engine unavailable", completed.errorMessage());
        SqlState.SqlServerEntry failed = state.getServer("failed-server").orElseThrow();
        assertEquals("Failed", failed.provisioningState());
        assertEquals("ContainerStartFailed", failed.failureCode());
    }

    @Test
    void canceledProvisioningCleansLateContainer() throws Exception {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        CountDownLatch started = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        when(manager.startServer(any())).thenAnswer(invocation -> {
            SqlState.SqlServerEntry desired = invocation.getArgument(0);
            started.countDown();
            release.acquireUninterruptibly();
            return desired.withContainer("late-container", 14330, "localhost");
        });
        service = new SqlProvisioningService(state, manager, Executors.newSingleThreadExecutor());
        SqlState.SqlServerEntry desired = server("canceled-server");
        state.putServer(desired);
        SqlProvisioningService.SqlProvisioningOperation operation = service.begin(desired);
        assertTrue(started.await(2, TimeUnit.SECONDS));

        service.cancel(desired.serverName());
        state.removeServer(desired.serverName());
        assertEquals("Canceled", service.get(operation.id()).orElseThrow().status());

        release.release();
        verify(manager, timeout(2_000)).stopServer(any());
    }

    @Test
    void boundsRetainedTerminalOperations() {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation ->
            ((SqlState.SqlServerEntry) invocation.getArgument(0))
                .withContainer("container-id", 14330, "localhost"));
        var executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(executor).execute(any());
        service = new SqlProvisioningService(state, manager, executor);

        String firstOperationId = null;
        String lastOperationId = null;
        for (int index = 0; index < 257; index++) {
            SqlState.SqlServerEntry desired = server("server-" + index);
            state.putServer(desired);
            String operationId = service.begin(desired).id();
            if (firstOperationId == null) {
                firstOperationId = operationId;
            }
            lastOperationId = operationId;
        }

        assertTrue(service.get(firstOperationId).isEmpty());
        assertTrue(service.get(lastOperationId).isPresent());
    }

    @Test
    void aStartedContainerKeepsTheChildrenWrittenWhileItStarted() {
        SqlState state = new SqlState(SqlStateTest.over(new InMemoryStorage<>()));
        SqlServerManager manager = mock(SqlServerManager.class);
        when(manager.startServer(any())).thenAnswer(invocation -> {
            // Requests that land while the container starts.
            state.putDatabase("busy-server",
                SqlState.SqlDatabaseEntry.create("appdb", "busy-server", null, null, null));
            state.putFirewallRule("busy-server", new SqlState.SqlFirewallRule("office", "10.0.0.1", "10.0.0.1"));
            state.removeDatabase("busy-server", "olddb");
            return ((SqlState.SqlServerEntry) invocation.getArgument(0))
                .withContainer("container-id", 14330, "localhost");
        });
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(executor).execute(any());
        service = new SqlProvisioningService(state, manager, executor);
        SqlState.SqlServerEntry desired = server("busy-server");
        state.putServer(desired);
        state.putDatabase("busy-server", SqlState.SqlDatabaseEntry.create("olddb", "busy-server", null, null, null));

        service.begin(state.getServer("busy-server").orElseThrow());

        SqlState.SqlServerEntry ready = state.getServer("busy-server").orElseThrow();
        assertEquals("Ready", ready.provisioningState());
        assertEquals("container-id", ready.containerId());
        assertTrue(state.databaseExists("busy-server", "appdb"));
        assertTrue(state.databaseExists("busy-server", "master"));
        assertFalse(state.databaseExists("busy-server", "olddb"));
        assertTrue(state.getFirewallRule("busy-server", "office").isPresent());
    }

    private SqlProvisioningService.SqlProvisioningOperation awaitTerminal(
            String operationId, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            SqlProvisioningService.SqlProvisioningOperation operation =
                service.get(operationId).orElseThrow();
            if (!operation.inProgress()) {
                return operation;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Operation did not complete within " + timeout);
    }

    private static SqlState.SqlServerEntry server(String name) {
        return new SqlState.SqlServerEntry(
            name, "sub-001", "rg-test", "eastus", "sa", "StrongPass1!",
            null, 0, "localhost", "Creating", null, null,
            Map.of(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), Instant.now());
    }
}
