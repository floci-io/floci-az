package io.floci.az.services;

import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.services.postgres.PostgresServerManager;
import io.floci.az.services.postgres.PostgresState;
import io.floci.az.services.sql.SqlServerManager;
import io.floci.az.services.sql.SqlState;
import io.floci.core.docker.PortAllocator;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A failed start must hand the configured host port back to the allocator.
 *
 * <p>This is the failure mode that makes {@code default-port} break silently rather than loudly.
 * The port is claimed before the container is built, so a start that throws anywhere before
 * ownership moves to {@code claimedPorts} leaves it reserved for the life of the process. Nothing
 * surfaces: the next create simply gets no port from {@code allocateIfFree} and falls back to an
 * OS-assigned port, so the configured port quietly stops being honoured.
 *
 * <p>The managers are driven directly with a mocked {@link ContainerLifecycleManager}, so the real
 * release path is what has to make this pass. PostgreSQL and SQL Server are covered because they
 * are the two that leaked; MySQL and MariaDB share the same structure.
 */
@QuarkusTest
@TestProfile(PortClaimReleaseTest.FixedPortProfile.class)
@DisplayName("Server managers — a failed start releases the claimed host port")
class PortClaimReleaseTest {

    // Ephemeral, not hardcoded: a port another process already owns would make allocateIfFree answer
    // 0, and these tests would fail for reasons that have nothing to do with claim cleanup.
    //
    // The value goes through a system property because Quarkus loads the profile and the test in
    // different classloaders: a plain static field is initialised twice and the config the emulator
    // booted with would not be the constant the assertions check.
    private static final String PG_PORT_PROPERTY = "flociaz.test.portclaim.pg";
    private static final String SQL_PORT_PROPERTY = "flociaz.test.portclaim.sql";

    private static int reserveTestPort(String property) {
        String existing = System.getProperty(property);
        if (existing != null) {
            return Integer.parseInt(existing);
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            int port = socket.getLocalPort();
            System.setProperty(property, String.valueOf(port));
            return port;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not find a free port for the test profile", e);
        }
    }

    private static int pgPort() {
        return reserveTestPort(PG_PORT_PROPERTY);
    }

    private static int sqlPort() {
        return reserveTestPort(SQL_PORT_PROPERTY);
    }

    public static class FixedPortProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                "floci-az.services.postgres.mocked", "false",
                "floci-az.services.postgres.default-port", String.valueOf(pgPort()),
                "floci-az.services.postgres.startup-timeout-seconds", "1",
                "floci-az.services.sql.mocked", "false",
                "floci-az.services.sql.accept-eula", "Y",
                "floci-az.services.sql.default-port", String.valueOf(sqlPort()));
        }
    }

    @InjectMock
    ContainerLifecycleManager containerManager;

    @Inject
    PortAllocator portAllocator;

    @Inject
    PostgresServerManager postgresManager;

    @Inject
    SqlServerManager sqlManager;

    @Test
    @DisplayName("PostgreSQL releases the claim when the container fails to start")
    void postgresReleasesClaimOnStartFailure() {
        when(containerManager.createAndStart(any(ContainerSpec.class)))
            .thenThrow(new RuntimeException("simulated: driver failed programming external connectivity"));

        assertThrows(RuntimeException.class, () -> postgresManager.startServer(postgresEntry()));

        ContainerSpec spec = assertClaimWasMade(pgPort(), 5432);
        assertEquals(identityLabels("postgres", "leak-test-pg"), resourceIdentityLabels(spec));
        assertEquals(pgPort(), portAllocator.allocateIfFree(pgPort()).orElse(0),
            "the configured port must be claimable again, or default-port silently stops working");
        portAllocator.release(pgPort());
    }

    @Test
    @DisplayName("SQL Server releases the claim when the container fails to start")
    void sqlReleasesClaimOnStartFailure() {
        when(containerManager.createAndStart(any(ContainerSpec.class)))
            .thenThrow(new RuntimeException("simulated: port is already allocated"));

        assertThrows(RuntimeException.class, () -> sqlManager.startServer(sqlEntry()));

        ContainerSpec spec = assertClaimWasMade(sqlPort(), 1433);
        assertEquals(identityLabels("sql", "leak-test-sql"), resourceIdentityLabels(spec));
        assertEquals(sqlPort(), portAllocator.allocateIfFree(sqlPort()).orElse(0),
            "the configured port must be claimable again, or default-port silently stops working");
        portAllocator.release(sqlPort());
    }

    @Test
    @DisplayName("PostgreSQL releases the claim when the port readback finds no endpoint")
    void postgresReleasesClaimWhenEndpointMissing() {
        // The container starts, but Docker reports no binding for the container port: the manager
        // throws on the readback, which is after createAndStart and before the claim is recorded.
        when(containerManager.createAndStart(any(ContainerSpec.class)))
            .thenReturn(new ContainerLifecycleManager.ContainerInfo("pg-container", Map.of()));

        assertThrows(RuntimeException.class, () -> postgresManager.startServer(postgresEntry()));

        assertClaimWasMade(pgPort(), 5432);
        assertEquals(pgPort(), portAllocator.allocateIfFree(pgPort()).orElse(0),
            "a failed port readback must not strand the claim");
        portAllocator.release(pgPort());
    }

    @Test
    @DisplayName("stopServer releases the claim even when the container teardown throws")
    void stopServerReleasesClaimWhenTeardownFails() throws IOException {
        ContainerLifecycleManager.EndpointInfo endpoint = new ContainerLifecycleManager.EndpointInfo("localhost", pgPort());
        // The readiness probe sends PostgreSQL's startup message to the claimed port and needs an answer, so
        // something has to listen there and reply while the server starts. It opens once the manager has
        // claimed the port (the claim needs it free) and closes before the teardown, whose assertions
        // reclaim the port.
        ServerSocket[] engine = new ServerSocket[1];
        when(containerManager.createAndStart(any(ContainerSpec.class))).thenAnswer(invocation -> {
            engine[0] = answeringAuthenticationOk(new ServerSocket(pgPort()));
            return new ContainerLifecycleManager.ContainerInfo("pg-running", Map.of(5432, endpoint));
        });

        PostgresState.ServerEntry started;
        try {
            started = postgresManager.startServer(postgresEntry());
        } finally {
            if (engine[0] != null) {
                engine[0].close();
            }
        }
        assertEquals(0, portAllocator.allocateIfFree(pgPort()).orElse(0), "the running server should still hold its port");

        // A daemon hiccup on teardown. Every caller of stopServer swallows this, and the delete
        // path has already dropped the server from state, so nothing would ever retry the release.
        doThrow(new RuntimeException("simulated: docker daemon unavailable"))
            .when(containerManager).stopAndRemove(any(), any());

        assertThrows(RuntimeException.class, () -> postgresManager.stopServer(started));

        assertEquals(pgPort(), portAllocator.allocateIfFree(pgPort()).orElse(0),
            "a failed teardown must not strand the claim: the port is unreachable for every later create");
        portAllocator.release(pgPort());
    }

    /**
     * Answers every connection on {@code socket} with PostgreSQL's AuthenticationOk ({@code 'R'}, length 8,
     * code 0), the reply that tells the readiness probe the server accepts sessions.
     */
    private static ServerSocket answeringAuthenticationOk(ServerSocket socket) {
        Thread acceptor = new Thread(() -> {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    OutputStream out = client.getOutputStream();
                    out.write(new byte[] {'R', 0, 0, 0, 8, 0, 0, 0, 0});
                    out.flush();
                    client.getInputStream().readAllBytes();
                } catch (IOException ignored) {
                    // The socket closes when the test is done with it; nothing is left to answer.
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return socket;
    }

    /**
     * Without this the assertions below pass for the wrong reason: if the manager threw before it
     * ever claimed the port, nothing was reserved and reclaiming it trivially succeeds. Checking the
     * spec Docker was asked to create proves the claim was made and applied.
     */
    private ContainerSpec assertClaimWasMade(int expectedHostPort, int containerPort) {
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(containerManager).createAndStart(spec.capture());
        assertEquals(expectedHostPort, spec.getValue().portBindings().get(containerPort),
            "the manager must have claimed and bound the configured port for this test to mean anything");
        return spec.getValue();
    }

    private static Map<String, String> identityLabels(String service, String serverName) {
        return Map.of(
            "io.floci", "az",
            "io.floci.service", service,
            "io.floci.resource-id", serverName,
            "io.floci.subscription", "sub",
            "io.floci.resource-group", "rg",
            "io.floci.location", "eastus");
    }

    private static Map<String, String> resourceIdentityLabels(ContainerSpec spec) {
        Map<String, String> labels = new HashMap<>(spec.labels());
        labels.keySet().removeIf(key -> !key.startsWith("io.floci"));
        return labels;
    }

    private PostgresState.ServerEntry postgresEntry() {
        return new PostgresState.ServerEntry(
            "leak-test-pg", "sub", "rg", "eastus", "16",
            "pgadmin", "Str0ng!Passw0rd", "Standard_B1ms", "Burstable", 32,
            null, 0, null, Map.of(), Map.of(), Map.of(), Map.of(), Instant.now());
    }

    private SqlState.SqlServerEntry sqlEntry() {
        return new SqlState.SqlServerEntry(
            "leak-test-sql", "sub", "rg", "eastus", "sa", "FlociAz_Strong123!",
            null, 0, "localhost", "Creating", null, null,
            Map.of(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), Instant.now());
    }
}
