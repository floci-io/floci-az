package io.floci.az.services.mariadb;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Databases of a container-backed MariaDB server are created and dropped in the running container, under the
 * spelling they were first created with, and come back when a restored server's container starts. The container
 * manager is mocked, so no Docker is needed.
 */
@QuarkusTest
@DisplayName("MariaDB databases reach the running container")
class MariaDbDatabaseLifecycleTest {

    private static final String BASE = "/subscriptions/mariadb-db-sub/resourceGroups/mariadb-db-rg"
            + "/providers/Microsoft.DBforMariaDB/servers/";
    private static final String API = "?api-version=2018-06-01";
    private static final String CONNECT = "/devstoreaccount1-mariadb/servers/db-mariadb/connect";
    private static final String CONTAINER_ID = "cid-db-mariadb";
    private static final String SERVER_BODY = "{\"location\":\"eastus\","
            + "\"properties\":{\"administratorLogin\":\"mariadbadmin\","
            + "\"administratorLoginPassword\":\"Original_Strong123!\",\"version\":\"10.3\","
            + "\"storageProfile\":{\"storageMB\":5120}}}";
    private static final String DATABASE_BODY = "{\"properties\":{\"charset\":\"utf8mb4\"}}";

    @InjectMock
    MariaDbServerManager serverManager;

    @Inject
    MariaDbState state;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        doAnswer(invocation -> ((MariaDbState.ServerEntry) invocation.getArgument(0))
                .withContainer(CONTAINER_ID, 3306, "localhost"))
                .when(serverManager).startServer(any());
        given().contentType("application/json").body(SERVER_BODY)
                .when().put(BASE + "db-mariadb" + API).then().statusCode(201);
    }

    @Test
    void aDatabaseIsCreatedAndDroppedUnderTheSpellingItWasCreatedWith() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mariadb/databases/AppDb" + API).then().statusCode(201);
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mariadb/databases/appdb" + API).then().statusCode(200);

        verify(serverManager, times(2)).createDatabase(any(), eq("AppDb"));

        given().when().delete(BASE + "db-mariadb/databases/APPDB" + API).then().statusCode(204);

        verify(serverManager).dropDatabase(any(), eq("AppDb"));
    }

    @Test
    void aDatabaseTheContainerRefusesIsNotStored() {
        doThrow(new RuntimeException("Creating database 'broken' failed"))
                .when(serverManager).createDatabase(any(), eq("broken"));

        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mariadb/databases/broken" + API).then().statusCode(500);

        given().when().get(BASE + "db-mariadb/databases/broken" + API).then().statusCode(404);
    }

    @Test
    void aRestoredServerRecreatesItsDatabasesWhenItsContainerStarts() {
        putDatabase("appdb", 201);
        restoreWithoutContainer();

        given().when().get(CONNECT).then().statusCode(200);

        verify(serverManager, times(2)).createDatabase(any(), eq("appdb"));
    }

    @Test
    void aDatabaseDeletedWhileItsServerStartsIsDroppedFromTheNewContainer() throws Exception {
        putDatabase("appdb", 201);
        restoreWithoutContainer();
        CountDownLatch release = holdStartup();

        CompletableFuture<Integer> connect = async(() -> given().get(CONNECT).statusCode());
        awaitRequestIn("ensureStarted", false);
        CompletableFuture<Integer> delete = async(() -> given()
                .delete(BASE + "db-mariadb/databases/appdb" + API).statusCode());
        awaitRequestIn("deleteDatabase", true);
        release.countDown();

        assertEquals(200, connect.get(20, TimeUnit.SECONDS));
        assertEquals(204, delete.get(20, TimeUnit.SECONDS));
        verify(serverManager).dropDatabase(argThat(entry -> CONTAINER_ID.equals(entry.containerId())), eq("appdb"));
    }

    @Test
    void aDatabaseCreatedWhileItsServerStartsIsCreatedInTheNewContainer() throws Exception {
        restoreWithoutContainer();
        CountDownLatch release = holdStartup();

        CompletableFuture<Integer> connect = async(() -> given().get(CONNECT).statusCode());
        awaitRequestIn("ensureStarted", false);
        CompletableFuture<Integer> put = async(() -> given().contentType("application/json").body(DATABASE_BODY)
                .put(BASE + "db-mariadb/databases/newdb" + API).statusCode());
        awaitRequestIn("createOrUpdateDatabase", true);
        release.countDown();

        assertEquals(200, connect.get(20, TimeUnit.SECONDS));
        assertEquals(201, put.get(20, TimeUnit.SECONDS));
        verify(serverManager).createDatabase(argThat(entry -> CONTAINER_ID.equals(entry.containerId())), eq("newdb"));
    }

    @Test
    void aConnectWaitsUntilTheRestoredDatabasesExist() throws Exception {
        putDatabase("appdb", 201);
        restoreWithoutContainer();
        CountDownLatch replaying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            replaying.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS), "replay was never released");
            return null;
        }).when(serverManager).createDatabase(any(), eq("appdb"));

        CompletableFuture<Integer> first = async(() -> given().get(CONNECT).statusCode());
        assertTrue(replaying.await(10, TimeUnit.SECONDS), "replay never began");
        CompletableFuture<Integer> second = async(() -> given().get(CONNECT).statusCode());
        // The second connect must queue behind the replay, not see the container and return early.
        awaitRequestIn("ensureStarted", true);
        release.countDown();

        assertEquals(200, first.get(20, TimeUnit.SECONDS));
        assertEquals(200, second.get(20, TimeUnit.SECONDS));
    }

    private static void putDatabase(String name, int status) {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mariadb/databases/" + name + API).then().statusCode(status);
    }

    /** What a restart with persistent storage leaves: the server and its databases, no container. */
    private void restoreWithoutContainer() {
        MariaDbState.ServerEntry stored = state.getServer("db-mariadb").orElseThrow();
        state.putServer(stored.withContainer(null, 0, null));
    }

    /** Makes the next container start wait for the returned latch. */
    private CountDownLatch holdStartup() {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertTrue(release.await(10, TimeUnit.SECONDS), "startup was never released");
            return ((MariaDbState.ServerEntry) invocation.getArgument(0)).withContainer(CONTAINER_ID, 3306, "localhost");
        }).when(serverManager).startServer(any());
        return release;
    }

    private static <T> CompletableFuture<T> async(Supplier<T> call) {
        return CompletableFuture.supplyAsync(call);
    }

    /**
     * Waits until a request thread is inside {@code method} of the handler: blocked on the server's lock when
     * {@code blocked}, or holding it (any state) otherwise.
     */
    private static void awaitRequestIn(String method, boolean blocked) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
                boolean inMethod = Arrays.stream(thread.getValue()).anyMatch(frame ->
                        frame.getClassName().equals(MariaDbHandler.class.getName())
                                && frame.getMethodName().equals(method));
                if (inMethod && (!blocked || thread.getKey().getState() == Thread.State.BLOCKED)) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        fail("No request thread reached " + method + (blocked ? " blocked on the server lock" : ""));
    }
}
