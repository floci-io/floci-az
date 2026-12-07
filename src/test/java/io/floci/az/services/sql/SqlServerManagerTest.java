package io.floci.az.services.sql;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerDetector;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.PortAllocator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SqlServerManagerTest {

    private static final String PASSWORD = "FlociAz_Strong123!";
    private static final String NEW_PASSWORD = "Rotated_Strong456!";
    private static final ContainerLifecycleManager.ExecResult OK = new ContainerLifecycleManager.ExecResult(0, "");
    private static final ContainerLifecycleManager.ContainerStateInfo RUNNING =
        new ContainerLifecycleManager.ContainerStateInfo("running", 0, null, null);

    private ContainerLifecycleManager containers;
    private SqlServerManager manager;

    @BeforeEach
    void setUp() {
        containers = mock(ContainerLifecycleManager.class);
        manager = new SqlServerManager(mock(EmulatorConfig.class), containers, mock(ContainerBuilder.class),
            mock(ContainerDetector.class), mock(PortAllocator.class));
    }

    @Test
    void readinessTimeoutFailsInsteadOfReportingSuccess() {
        assertThrows(IllegalStateException.class,
                () -> SqlServerManager.waitForReady("127.0.0.1", 1, 0));
    }

    @Test
    void aNamedAdministratorLoginIsCreatedAsSysadminWithItsSecretsOutOfTheCommandLine() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class))).thenReturn(OK);

        manager.createAdminLogin("cid-1", "sql]admin", "It's_Strong1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(containers).execInContainer(eq("cid-1"), env.capture(), command.capture());
        assertThat(env.getValue(), hasItem("SQLCMDPASSWORD=It's_Strong1"));
        assertThat(env.getValue(), hasItem("FLOCI_LOGIN=sql]]admin"));
        assertThat(env.getValue(), hasItem("FLOCI_PWD=It''s_Strong1"));
        String argv = String.join(" ", command.getValue());
        assertThat(argv, containsString("CREATE LOGIN [$(FLOCI_LOGIN)] WITH PASSWORD = N'$(FLOCI_PWD)'"));
        assertThat(argv, containsString("ALTER SERVER ROLE sysadmin ADD MEMBER [$(FLOCI_LOGIN)]"));
        assertThat(argv, not(containsString("Strong1")));
        assertThat(argv, not(containsString("sql]admin")));
    }

    @Test
    void theSaLoginIsNotCreatedAgain() {
        manager.createAdminLogin("cid-1", "SA", PASSWORD);

        verify(containers, never()).execInContainer(anyString(), anyList(), any(String[].class));
    }

    @Test
    void aRefusedLoginCreationFailsWithoutRepeatingThePassword() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "Msg 15025: near '" + PASSWORD + "'"));

        SqlServerManager.SqlStartupException failure = assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.createAdminLogin("cid-1", "sqladmin", PASSWORD));

        assertThat(failure.code(), equalTo("ContainerStartFailed"));
        assertThat(failure.getMessage(), not(containsString(PASSWORD)));
    }

    @Test
    void aContainerThatExitsOverItsPasswordFailsAsPasswordNotComplex() {
        when(containers.containerState("cid-1")).thenReturn(Optional.of(
            new ContainerLifecycleManager.ContainerStateInfo("exited", 255, null, null)));
        when(containers.logs(eq("cid-1"), any(), eq(false))).thenReturn(
            "ERROR: Unable to set system administrator password: Password validation failed. The password does "
                + "not meet SQL Server password policy requirements\nSQL Trace was stopped due to server shutdown.\n");

        SqlServerManager.SqlStartupException failure = assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.awaitLogin("cid-1", "password123", 30));

        assertThat(failure.code(), equalTo("PasswordNotComplex"));
    }

    @Test
    void aContainerThatExitsForAnotherReasonFailsAsAStartFailure() {
        when(containers.containerState("cid-1")).thenReturn(Optional.of(
            new ContainerLifecycleManager.ContainerStateInfo("exited", 1, null, null)));
        when(containers.logs(eq("cid-1"), any(), eq(false))).thenReturn("something else\n");

        SqlServerManager.SqlStartupException failure = assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.awaitLogin("cid-1", PASSWORD, 30));

        assertThat(failure.code(), equalTo("ContainerStartFailed"));
        assertThat(failure.getMessage(), containsString("code 1"));
    }

    @Test
    void readinessWaitsUntilSaCanLogIn() {
        when(containers.containerState("cid-1")).thenReturn(Optional.of(RUNNING));
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "Login failed"))
            .thenReturn(OK);

        assertDoesNotThrow(() -> manager.awaitLogin("cid-1", PASSWORD, 30));

        verify(containers, times(2)).execInContainer(eq("cid-1"), anyList(), any(String[].class));
    }

    @Test
    void readinessGivesUpWhenSaNeverLogsIn() {
        when(containers.containerState("cid-1")).thenReturn(Optional.of(RUNNING));
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "Login failed"));

        assertThrows(IllegalStateException.class, () -> manager.awaitLogin("cid-1", PASSWORD, 0));
    }

    @Test
    void aPasswordChangeAltersTheAdministratorLoginAndSaAsSaWithTheOldPassword() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class))).thenReturn(OK);

        manager.rotateAdminPassword(server("sqladmin"), NEW_PASSWORD);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(containers).execInContainer(eq("cid-1"), env.capture(), command.capture());
        assertThat(env.getValue(), hasItem("SQLCMDPASSWORD=" + PASSWORD));
        assertThat(env.getValue(), hasItem("FLOCI_PWD=" + NEW_PASSWORD));
        String argv = String.join(" ", command.getValue());
        assertThat(argv, containsString("ALTER LOGIN [$(FLOCI_LOGIN)] WITH PASSWORD = N'$(FLOCI_PWD)'"));
        assertThat(argv, containsString("ALTER LOGIN [sa] WITH PASSWORD = N'$(FLOCI_PWD)'"));
        assertThat(argv, not(containsString(NEW_PASSWORD)));
    }

    @Test
    void aRefusedPasswordChangeFails() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "Msg 15118: password validation failed"));

        assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.rotateAdminPassword(server("sqladmin"), NEW_PASSWORD));
    }

    @Test
    void aPasswordChangeWhoseExecOutlivesItsWaitCountsOnceTheNewPasswordWorks() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenAnswer(invocation -> {
                List<String> env = invocation.getArgument(1);
                if (command(invocation.getArguments()).contains("ALTER LOGIN")) {
                    return new ContainerLifecycleManager.ExecResult(-1, "");
                }
                return env.contains("SQLCMDPASSWORD=" + NEW_PASSWORD) ? OK
                    : new ContainerLifecycleManager.ExecResult(1, "Login failed");
            });

        assertDoesNotThrow(() -> manager.rotateAdminPassword(server("sqladmin"), NEW_PASSWORD));
    }

    @Test
    void aRetryAfterAChangeThatLandedLateSettlesIt() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenAnswer(invocation -> {
                List<String> env = invocation.getArgument(1);
                // The stored (old) password no longer logs in as sa; the new one does.
                return env.contains("SQLCMDPASSWORD=" + NEW_PASSWORD) ? OK
                    : new ContainerLifecycleManager.ExecResult(1, "Login failed for user 'sa'");
            });

        assertDoesNotThrow(() -> manager.rotateAdminPassword(server("sqladmin"), NEW_PASSWORD));
    }

    @Test
    void aChangeThatLandsAfterItsRequestGaveUpDoesNotStrandTheNextChange() {
        String thirdPassword = "Third_Strong789!";
        String[] saPassword = {PASSWORD};
        boolean[] firstChangeLanded = {false};
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenAnswer(invocation -> {
                List<String> env = invocation.getArgument(1);
                if (!env.contains("SQLCMDPASSWORD=" + saPassword[0])) {
                    return new ContainerLifecycleManager.ExecResult(1, "Login failed for user 'sa'");
                }
                if (!command(invocation.getArguments()).contains("ALTER LOGIN")) {
                    return OK;
                }
                String target = env.contains("FLOCI_PWD=" + NEW_PASSWORD) ? NEW_PASSWORD : thirdPassword;
                if (NEW_PASSWORD.equals(target) && !firstChangeLanded[0]) {
                    // The first change outlives every wait and is reported unknown.
                    return new ContainerLifecycleManager.ExecResult(-1, "");
                }
                saPassword[0] = target;
                return OK;
            });
        manager.unsettledChangeWaitMillis = 0;

        assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.rotateAdminPassword(server("sqladmin"), NEW_PASSWORD));
        // The request gave up, the stored password stays the old one, and then the change lands.
        firstChangeLanded[0] = true;
        saPassword[0] = NEW_PASSWORD;

        assertDoesNotThrow(() -> manager.rotateAdminPassword(server("sqladmin"), thirdPassword));
        assertThat(saPassword[0], equalTo(thirdPassword));
    }

    @Test
    void aDatabaseIsCreatedIfMissingWithItsNameEscapedForBothPlacesItIsUsed() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class))).thenReturn(OK);

        manager.createDatabase(server("sqladmin"), "it's]db");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(containers).execInContainer(eq("cid-1"), env.capture(), command.capture());
        assertThat(env.getValue(), hasItem("FLOCI_DB=it's]]db"));
        assertThat(env.getValue(), hasItem("FLOCI_DB_NAME=it''s]db"));
        assertThat(env.getValue(), hasItem("SQLCMDPASSWORD=" + PASSWORD));
        assertThat(String.join(" ", command.getValue()),
            containsString("IF DB_ID(N'$(FLOCI_DB_NAME)') IS NULL CREATE DATABASE [$(FLOCI_DB)]"));
    }

    @Test
    void aDropRollsBackOpenConnectionsFirst() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class))).thenReturn(OK);

        manager.dropDatabase(server("sqladmin"), "appdb");

        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(containers).execInContainer(eq("cid-1"), anyList(), command.capture());
        String argv = String.join(" ", command.getValue());
        assertThat(argv, containsString("SET SINGLE_USER WITH ROLLBACK IMMEDIATE"));
        assertThat(argv, containsString("DROP DATABASE [$(FLOCI_DB)]"));
    }

    @Test
    void theSystemDatabasesAreNeverCreatedOrDropped() {
        manager.createDatabase(server("sqladmin"), "master");
        manager.dropDatabase(server("sqladmin"), "TempDB");

        verify(containers, never()).execInContainer(anyString(), anyList(), any(String[].class));
    }

    @Test
    void aRefusedDatabaseCreateFails() {
        when(containers.execInContainer(eq("cid-1"), anyList(), any(String[].class)))
            .thenReturn(new ContainerLifecycleManager.ExecResult(1, "Msg 1801: Database already exists"));

        assertThrows(SqlServerManager.SqlStartupException.class,
            () -> manager.createDatabase(server("sqladmin"), "appdb"));
    }

    @Test
    void thePasswordPolicyIsSqlServersThreeOfFourCategories() {
        assertTrue(SqlServerManager.meetsPasswordPolicy("FlociAz_Strong123!"));
        assertTrue(SqlServerManager.meetsPasswordPolicy("lowerUPPER123"));
        assertTrue(SqlServerManager.meetsPasswordPolicy("lower_123!"));
        assertFalse(SqlServerManager.meetsPasswordPolicy("password123"));
        assertFalse(SqlServerManager.meetsPasswordPolicy("Sh0rt!"));
        assertFalse(SqlServerManager.meetsPasswordPolicy("x".repeat(129) + "A1!"));
    }

    /** The exec's argv, however Mockito passed the varargs. */
    private static String command(Object[] arguments) {
        StringBuilder command = new StringBuilder();
        for (int i = 2; i < arguments.length; i++) {
            command.append(arguments[i] instanceof String[] parts ? String.join(" ", parts) : arguments[i]).append(' ');
        }
        return command.toString();
    }

    private static SqlState.SqlServerEntry server(String login) {
        return new SqlState.SqlServerEntry("srv1", "sub", "rg", "eastus", login, PASSWORD,
            "cid-1", 1433, "localhost", Map.of(), Map.of(), Map.of(), Instant.now());
    }
}
