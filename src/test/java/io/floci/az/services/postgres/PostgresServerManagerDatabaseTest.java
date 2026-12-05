package io.floci.az.services.postgres;

import io.floci.az.core.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The real {@link PostgresServerManager#createDatabase} and {@link PostgresServerManager#dropDatabase} against a
 * mocked container runtime: the statements they send, and how they read each way the exec can come back.
 */
@DisplayName("PostgreSQL databases created and dropped inside the container")
class PostgresServerManagerDatabaseTest {

    private static final String PASSWORD = "Original_Strong123!";
    private static final int UNFINISHED = -1;

    private ContainerLifecycleManager containers;
    private PostgresServerManager manager;

    @BeforeEach
    void setUp() {
        containers = mock(ContainerLifecycleManager.class);
        manager = new PostgresServerManager();
        manager.containerManager = containers;
    }

    @Test
    void aNewDatabaseIsLookedUpThenCreatedWithItsNameQuoted() {
        List<String> sent = answer(false, new ContainerLifecycleManager.ExecResult(0, "CREATE DATABASE\n"));

        manager.createDatabase(entry(), "my\"db");

        assertThat(sent, hasSize(2));
        assertThat(sent.get(0), containsString("pg_database WHERE datname = 'my\"db'"));
        assertThat(sent.get(1), containsString("CREATE DATABASE \"my\"\"db\""));
        assertThat(sent.get(1), not(containsString(PASSWORD)));
    }

    @Test
    void aDatabaseThatAlreadyExistsIsLeftAlone() {
        List<String> sent = answer(true, null);

        manager.createDatabase(entry(), "appdb");

        assertThat(sent, hasSize(1));
    }

    @Test
    void theImagesOwnDatabasesAreNeverCreatedOrDropped() {
        manager.createDatabase(entry(), "postgres");
        manager.dropDatabase(entry(), "template1");

        verify(containers, never()).execInContainer(anyString(), anyList(), any(String[].class));
    }

    @Test
    void anUnfinishedCreateCountsAsDoneWhenTheDatabaseIsThereAfterwards() {
        List<Boolean> lookups = new ArrayList<>(List.of(false, true));
        answerLookups(lookups, new ContainerLifecycleManager.ExecResult(UNFINISHED, ""));

        assertDoesNotThrow(() -> manager.createDatabase(entry(), "appdb"));
    }

    @Test
    void aRefusedCreateFailsWithoutThePassword() {
        answer(false, new ContainerLifecycleManager.ExecResult(1,
            "ERROR:  permission denied, PGPASSWORD=" + PASSWORD + "\n"));

        RuntimeException failure = assertThrows(RuntimeException.class,
            () -> manager.createDatabase(entry(), "appdb"));

        assertThat(failure.getMessage(), containsString("Creating database 'appdb' failed"));
        assertThat(failure.getMessage(), not(containsString(PASSWORD)));
    }

    @Test
    void aDropClosesOpenConnections() {
        List<String> sent = answer(true, new ContainerLifecycleManager.ExecResult(0, "DROP DATABASE\n"));

        manager.dropDatabase(entry(), "appdb");

        assertThat(sent.get(0), containsString("DROP DATABASE IF EXISTS \"appdb\" WITH (FORCE)"));
    }

    @Test
    void aRefusedDropFails() {
        answer(true, new ContainerLifecycleManager.ExecResult(1, "ERROR:  boom\n"));

        assertThrows(RuntimeException.class, () -> manager.dropDatabase(entry(), "appdb"));
    }

    /** Answers the pg_database lookup with {@code exists} and any other statement with {@code statement}. */
    private List<String> answer(boolean exists, ContainerLifecycleManager.ExecResult statement) {
        return answerLookups(new ArrayList<>(List.of(exists)), statement);
    }

    /** Answers each pg_database lookup with the next of {@code lookups} (the last repeats). */
    private List<String> answerLookups(List<Boolean> lookups, ContainerLifecycleManager.ExecResult statement) {
        List<String> sent = new ArrayList<>();
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenAnswer((InvocationOnMock invocation) -> {
                Object[] args = invocation.getArguments();
                StringBuilder command = new StringBuilder();
                for (int i = 2; i < args.length; i++) {
                    command.append(args[i] instanceof String[] parts ? String.join(" ", parts) : args[i]).append(' ');
                }
                sent.add(command.toString());
                if (command.indexOf("pg_database") >= 0) {
                    boolean exists = lookups.size() > 1 ? lookups.remove(0) : lookups.get(0);
                    return new ContainerLifecycleManager.ExecResult(0, exists ? "1\n" : "");
                }
                return statement;
            });
        return sent;
    }

    private static PostgresState.ServerEntry entry() {
        return new PostgresState.ServerEntry(
            "db-pg", "sub", "rg", "eastus", "16", "pgadmin", PASSWORD,
            "Standard_B1ms", "Burstable", 32, "cid-1", 5432, "localhost",
            Map.of(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
            Instant.now());
    }
}
