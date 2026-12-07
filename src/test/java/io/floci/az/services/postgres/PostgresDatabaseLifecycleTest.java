package io.floci.az.services.postgres;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Databases of a container-backed flexible server are created and dropped in the running container, under the
 * spelling they were first created with. The container manager is mocked, so no Docker is needed.
 */
@QuarkusTest
@DisplayName("PostgreSQL databases reach the running container")
class PostgresDatabaseLifecycleTest {

    private static final String BASE = "/subscriptions/pg-db-sub/resourceGroups/pg-db-rg"
            + "/providers/Microsoft.DBforPostgreSQL/flexibleServers/";
    private static final String API = "?api-version=2025-08-01";
    private static final String SERVER_BODY = "{\"location\":\"eastus\","
            + "\"sku\":{\"name\":\"Standard_B1ms\",\"tier\":\"Burstable\"},"
            + "\"properties\":{\"administratorLogin\":\"pgadmin\","
            + "\"administratorLoginPassword\":\"Original_Strong123!\",\"version\":\"16\"}}";
    private static final String DATABASE_BODY = "{\"properties\":{\"charset\":\"UTF8\",\"collation\":\"en_US.utf8\"}}";

    @InjectMock
    PostgresServerManager serverManager;

    @Inject
    PostgresState state;

    private CountDownLatch starting;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        doAnswer(invocation -> ((PostgresState.ServerEntry) invocation.getArgument(0))
                .withContainer("cid-db-pg", 5432, "localhost"))
                .when(serverManager).startServer(any());
        given().contentType("application/json").body(SERVER_BODY)
                .when().put(BASE + "db-pg" + API).then().statusCode(202);
    }

    @Test
    void aDatabaseIsCreatedAndDroppedUnderTheSpellingItWasCreatedWith() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/AppDb" + API).then().statusCode(202);
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/appdb" + API).then().statusCode(202);

        verify(serverManager, times(2)).createDatabase(any(), eq("AppDb"));

        given().when().delete(BASE + "db-pg/databases/APPDB" + API).then().statusCode(204);

        verify(serverManager).dropDatabase(any(), eq("AppDb"));
        given().when().get(BASE + "db-pg/databases/AppDb" + API).then().statusCode(404);
    }

    @Test
    void aDatabaseTheContainerRefusesIsNotStored() {
        doThrow(new RuntimeException("Creating database 'broken' failed"))
                .when(serverManager).createDatabase(any(), eq("broken"));

        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/broken" + API).then().statusCode(500);

        given().when().get(BASE + "db-pg/databases/broken" + API).then().statusCode(404);
    }

    @Test
    void aDropTheContainerRefusesKeepsTheDatabase() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/keep" + API).then().statusCode(202);
        doThrow(new RuntimeException("Dropping database 'keep' failed"))
                .when(serverManager).dropDatabase(any(), eq("keep"));

        given().when().delete(BASE + "db-pg/databases/keep" + API).then().statusCode(500);

        given().when().get(BASE + "db-pg/databases/keep" + API).then().statusCode(200);
    }

    @Test
    void aDatabaseCreatedWhileTheContainerStartsIsCreatedInIt() throws Exception {
        CountDownLatch release = startParked();
        CompletableFuture<Integer> create = createServerAsync("starting-pg");

        CompletableFuture<Integer> database = CompletableFuture.supplyAsync(() -> given()
                .contentType("application/json").body(DATABASE_BODY)
                .put(BASE + "starting-pg/databases/appdb" + API).statusCode());
        assertThrows(TimeoutException.class, () -> database.get(500, TimeUnit.MILLISECONDS),
                "the database PUT must wait for the container it has to create the database in");

        release.countDown();
        assertEquals(202, create.get(20, TimeUnit.SECONDS));
        assertEquals(202, database.get(20, TimeUnit.SECONDS));

        verify(serverManager).createDatabase(
                argThat(entry -> "cid-starting-pg".equals(entry.containerId())), eq("appdb"));
    }

    @Test
    void aDatabaseDeletedWhileTheContainerStartsIsDroppedInIt() throws Exception {
        CountDownLatch release = startParked();
        CompletableFuture<Integer> create = createServerAsync("starting-pg");
        // What a database PUT that took the lock before the start leaves behind: a record and no container.
        state.putDatabase("starting-pg", PostgresState.DatabaseEntry.create("appdb", "starting-pg", "", ""));

        CompletableFuture<Integer> delete = CompletableFuture.supplyAsync(() -> given()
                .delete(BASE + "starting-pg/databases/appdb" + API).statusCode());
        assertThrows(TimeoutException.class, () -> delete.get(500, TimeUnit.MILLISECONDS),
                "the database DELETE must wait for the container it has to drop the database in");

        release.countDown();
        assertEquals(202, create.get(20, TimeUnit.SECONDS));
        assertEquals(204, delete.get(20, TimeUnit.SECONDS));

        verify(serverManager).dropDatabase(
                argThat(entry -> "cid-starting-pg".equals(entry.containerId())), eq("appdb"));
    }

    @Test
    void aDatabaseRecordedBeforeTheContainerStartedIsCreatedOnceItRuns() throws Exception {
        CountDownLatch release = startParked();
        CompletableFuture<Integer> create = createServerAsync("starting-pg");
        state.putDatabase("starting-pg", PostgresState.DatabaseEntry.create("Early", "starting-pg", "", ""));

        release.countDown();
        assertEquals(202, create.get(20, TimeUnit.SECONDS));

        verify(serverManager).createDatabase(
                argThat(entry -> "cid-starting-pg".equals(entry.containerId())), eq("Early"));
        given().when().get(BASE + "starting-pg/databases/early" + API).then().statusCode(200);
    }

    /** Parks the next container start, which the create runs holding the server's lock, until released. */
    private CountDownLatch startParked() {
        starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            starting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS), "startup was never released");
            PostgresState.ServerEntry entry = invocation.getArgument(0);
            return entry.withContainer("cid-" + entry.serverName(), 5432, "localhost");
        }).when(serverManager).startServer(any());
        return release;
    }

    /** Starts a server create and returns once its container start is parked. */
    private CompletableFuture<Integer> createServerAsync(String name) throws InterruptedException {
        CompletableFuture<Integer> create = CompletableFuture.supplyAsync(() -> given()
                .contentType("application/json").body(SERVER_BODY)
                .put(BASE + name + API).statusCode());
        assertTrue(starting.await(10, TimeUnit.SECONDS), "container startup never began");
        return create;
    }

    @Test
    void aRestoredServerStartsItsContainerAndRecreatesItsDatabasesOnConnect() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/appdb" + API).then().statusCode(202);
        // What a restart with persistent storage leaves: the server and its databases, no container.
        PostgresState.ServerEntry stored = state.getServer("db-pg").orElseThrow();
        state.putServer(stored.withContainer(null, 0, null));

        given().when().get("/devstoreaccount1-postgres/flexibleServers/db-pg/connect").then().statusCode(200);

        verify(serverManager, times(2)).startServer(any());
        verify(serverManager, times(2)).createDatabase(any(), eq("appdb"));
    }

    @Test
    void aRestoredServersDatabasesExistBeforeItsContainerIsPublished() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-pg/databases/appdb" + API).then().statusCode(202);
        PostgresState.ServerEntry stored = state.getServer("db-pg").orElseThrow();
        state.putServer(stored.withContainer(null, 0, null));
        List<String> publishedWhileCreating = new ArrayList<>();
        doAnswer(invocation -> {
            publishedWhileCreating.add(String.valueOf(state.getServer("db-pg").orElseThrow().containerId()));
            return null;
        }).when(serverManager).createDatabase(any(), eq("appdb"));

        given().when().get("/devstoreaccount1-postgres/flexibleServers/db-pg/connect").then().statusCode(200);

        // A /connect that sees the container skips the lock, so the database must exist before it is attached.
        assertEquals(List.of("null"), publishedWhileCreating);
    }
}
