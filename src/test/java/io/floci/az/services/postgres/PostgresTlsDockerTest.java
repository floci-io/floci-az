package io.floci.az.services.postgres;

import io.floci.az.core.docker.ContainerLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real {@code postgres} container with TLS on, checked with the image's own {@code psql}. Needs Docker. */
@QuarkusTest
@TestProfile(PostgresTlsDockerTest.TlsProfile.class)
class PostgresTlsDockerTest {

    public static class TlsProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.postgres.tls-enabled", "true");
        }
    }

    private static final String NAME = "docker-test-pg-tls";
    private static final String PASSWORD = "FlociAz_Strong123!";
    private static final String PATH = "/subscriptions/test-sub-pg-tls/resourceGroups/test-rg-pg-tls/providers"
        + "/Microsoft.DBforPostgreSQL/flexibleServers/" + NAME + "?api-version=2025-08-01";

    @Inject
    PostgresState state;

    @Inject
    ContainerLifecycleManager containers;

    @BeforeEach
    void createServer() {
        assumeTrue(Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null,
            "Docker is not available");
        given().contentType("application/json").body("""
                {"location": "eastus", "properties": {"version": "16", "administratorLogin": "psqladmin",
                 "administratorLoginPassword": "%s"}}""".formatted(PASSWORD))
            .when().put(PATH).then().statusCode(202);
    }

    @AfterEach
    void deleteServer() {
        given().delete(PATH);
    }

    @Test
    void theServerPresentsAVerifiableCertificateAndStillTakesPlainConnections() {
        given().when().get("/devstoreaccount1-postgres/flexibleServers/" + NAME + "/connect")
            .then().statusCode(200)
            .body("jdbcUrl", endsWith("&sslmode=require"))
            .body("dotNet", containsString("SSL Mode=Require"));

        assertEquals("t", connectionUsesTls("sslmode=verify-full sslrootcert=/tls/ca.crt"));
        assertEquals("f", connectionUsesTls("sslmode=disable"));
    }

    @Test
    void onlyTheServersOwnUserCanReadTheKey() {
        given().when().get("/devstoreaccount1-postgres/flexibleServers/" + NAME + "/connect")
            .then().statusCode(200);
        String containerId = state.getServer(NAME).orElseThrow().containerId();

        assertEquals("600 postgres", containers.execInContainer(containerId, "sh", "-c",
            "stat -c '%a %U' \"$PGDATA/server.key\"").output().strip());
        assertEquals("ca.crt server.crt", containers.execInContainer(containerId, "sh", "-c",
            "cd /tls && echo *").output().strip());
    }

    private String connectionUsesTls(String options) {
        ContainerLifecycleManager.ExecResult result = containers.execInContainer(
            state.getServer(NAME).orElseThrow().containerId(), List.of("PGPASSWORD=" + PASSWORD),
            "psql", "host=localhost user=psqladmin dbname=postgres " + options, "-tAc",
            "SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()");
        assertEquals(0, result.exitCode(), result.output());
        return result.output().strip();
    }
}
