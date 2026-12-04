package io.floci.az.services.mysql;

import io.floci.az.core.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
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
 * The real {@link MySqlServerManager#createDatabase} and {@link MySqlServerManager#dropDatabase} against a mocked
 * container runtime: the statements they send, and what a failure says.
 */
@DisplayName("MySQL databases created and dropped inside the container")
class MySqlServerManagerDatabaseTest {

    private static final String PASSWORD = "Original_Strong123!";

    private ContainerLifecycleManager containers;
    private MySqlServerManager manager;

    @BeforeEach
    void setUp() {
        containers = mock(ContainerLifecycleManager.class);
        manager = new MySqlServerManager();
        manager.containerManager = containers;
    }

    @Test
    void aDatabaseIsCreatedIfMissingWithItsNameQuotedAndThePasswordOutOfTheCommandLine() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(0, ""));

        manager.createDatabase(entry(), "app`db");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(containers).execInContainer(eq("cid-1"), env.capture(), command.capture());
        assertThat(String.join(" ", command.getValue()), containsString("mysql -uroot"));
        assertThat(String.join(" ", command.getValue()), not(containsString(PASSWORD)));
        assertThat(env.getValue(), hasItem("MYSQL_PWD=" + PASSWORD));
        assertThat(env.getValue(),
            hasItem(MySqlServerManager.ROTATION_SQL_ENV + "=CREATE DATABASE IF NOT EXISTS `app``db`;"));
    }

    @Test
    void aDatabaseIsDroppedIfPresent() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(0, ""));

        manager.dropDatabase(entry(), "appdb");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(containers).execInContainer(eq("cid-1"), env.capture(), any(String[].class));
        assertThat(env.getValue(), hasItem(MySqlServerManager.ROTATION_SQL_ENV + "=DROP DATABASE IF EXISTS `appdb`;"));
    }

    @Test
    void theEnginesOwnSchemasAreNeverTouched() {
        manager.createDatabase(entry(), "mysql");
        manager.dropDatabase(entry(), "INFORMATION_SCHEMA");
        manager.dropDatabase(entry(), "sys");

        verify(containers, never()).execInContainer(anyString(), anyList(), any(String[].class));
    }

    @Test
    void aRefusedStatementFailsWithoutThePassword() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "ERROR 1044: denied, MYSQL_PWD=" + PASSWORD));

        RuntimeException failure = assertThrows(RuntimeException.class,
            () -> manager.createDatabase(entry(), "appdb"));

        assertThat(failure.getMessage(), containsString("Creating database 'appdb' failed"));
        assertThat(failure.getMessage(), not(containsString(PASSWORD)));
    }

    @Test
    void anUnfinishedStatementFails() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(-1, ""));

        assertThrows(RuntimeException.class, () -> manager.dropDatabase(entry(), "appdb"));
    }

    private static MySqlState.ServerEntry entry() {
        return new MySqlState.ServerEntry(
            "db-mysql", "sub", "rg", "eastus", "8.0.21", "myadmin", PASSWORD,
            "Standard_B1ms", "Burstable", 20, "cid-1", 3306, "localhost",
            Map.of(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
            Instant.now());
    }
}
