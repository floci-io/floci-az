package io.floci.az.services.sql;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(SqlHandlerAsyncManagedTest.AsyncManagedProfile.class)
class SqlHandlerAsyncManagedTest {

    private static final String SERVER_URL = "/subscriptions/test-sub/resourceGroups/test-rg"
        + "/providers/Microsoft.Sql/servers/asyncserver?api-version=2021-11-01";
    private static final String BODY = "{\"location\":\"eastus\",\"properties\":{"
        + "\"administratorLogin\":\"sa\","
        + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}";

    @InjectMock
    SqlServerManager serverManager;

    @Inject
    SqlState state;

    private CountDownLatch startEntered;
    private CountDownLatch releaseStart;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        startEntered = new CountDownLatch(1);
        releaseStart = new CountDownLatch(1);
        when(serverManager.startServer(any())).thenAnswer(invocation -> {
            SqlState.SqlServerEntry desired = invocation.getArgument(0);
            startEntered.countDown();
            if (!releaseStart.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test timed out waiting to release provisioning");
            }
            return desired.withContainer("container-id", 14330, "localhost");
        });
    }

    @AfterEach
    void releaseWorker() {
        releaseStart.countDown();
    }

    @Test
    void managedCreateUsesLocationPollingAndDeterministicRetries() throws Exception {
        Instant requestStarted = Instant.now();
        Response create = given()
            .contentType("application/json")
            .body(BODY)
            .when().put(SERVER_URL);

        assertEquals(202, create.statusCode());
        assertTrue(Duration.between(requestStarted, Instant.now()).compareTo(Duration.ofSeconds(2)) < 0);
        assertTrue(startEntered.await(2, TimeUnit.SECONDS));
        String operationLocation = create.header("Location");
        assertNotNull(operationLocation);
        assertTrue(operationLocation.contains("/providers/Microsoft.Sql/locations/eastus/"
            + "serverOperationResults/"));
        assertEquals("1", create.header("Retry-After"));
        assertEquals("Creating", create.jsonPath().getString("properties.state"));

        given()
            .contentType("application/json")
            .body(BODY)
            .when().put(SERVER_URL)
            .then().statusCode(202)
            .header("Location", equalTo(operationLocation));

        given()
            .contentType("application/json")
            .body(BODY.replace("eastus", "westus"))
            .when().put(SERVER_URL)
            .then().statusCode(409)
            .body("error.code", equalTo("ConflictingServerOperation"));

        given()
            .when().get(operationLocation)
            .then().statusCode(202)
            .body("status", equalTo("InProgress"));

        given()
            .when().get(SERVER_URL)
            .then().statusCode(200)
            .body("properties.state", equalTo("Creating"));

        releaseStart.countDown();
        awaitSucceeded(operationLocation, Duration.ofSeconds(5));

        given()
            .when().get(SERVER_URL)
            .then().statusCode(200)
            .body("properties.state", equalTo("Ready"));

        given()
            .when().get("/devstoreaccount1-sql/servers/asyncserver/connect")
            .then().statusCode(200)
            .body("host", equalTo("localhost"))
            .body("port", equalTo(14330));
    }

    @Test
    void managedPutReprovisionsRestoredReadyServerWithoutRuntime() throws Exception {
        state.putServer(new SqlState.SqlServerEntry(
            "asyncserver", "test-sub", "test-rg", "eastus", "sa",
            "FlociAz_Strong123!", null, 0, "localhost", "Ready", null, null,
            Map.of(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), Instant.now()));

        Response retry = given()
            .contentType("application/json")
            .body(BODY)
            .when().put(SERVER_URL);

        assertEquals(202, retry.statusCode());
        assertEquals("Creating", retry.jsonPath().getString("properties.state"));
        assertTrue(startEntered.await(2, TimeUnit.SECONDS));

        releaseStart.countDown();
        awaitSucceeded(retry.header("Location"), Duration.ofSeconds(5));

        given()
            .when().get("/devstoreaccount1-sql/servers/asyncserver/connect")
            .then().statusCode(200)
            .body("port", equalTo(14330));
    }

    @Test
    void failedProvisioningPollReturnsArmErrorStatus() throws Exception {
        doThrow(new IllegalStateException("container failed"))
            .when(serverManager).startServer(any());

        Response create = given()
            .contentType("application/json")
            .body(BODY)
            .when().put(SERVER_URL);

        Response failed = awaitFailed(create.header("Location"), Duration.ofSeconds(5));
        assertEquals(500, failed.statusCode());
        assertEquals("ContainerStartFailed", failed.jsonPath().getString("error.code"));
        assertEquals("container failed", failed.jsonPath().getString("error.message"));
    }

    @Test
    void aPasswordOutsideSqlServersPolicyIsRefusedBeforeAnyContainerStarts() {
        given()
            .contentType("application/json")
            .body(BODY.replace("FlociAz_Strong123!", "password123"))
            .when().put(SERVER_URL)
            .then().statusCode(400)
            .body("error.code", equalTo("PasswordNotComplex"));

        verify(serverManager, never()).startServer(any());
        given().when().get(SERVER_URL).then().statusCode(404);
    }

    @Test
    void anEntraOnlyCreateStartsWithAGeneratedPasswordSqlServerAccepts() throws Exception {
        Response create = given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"administrators\":{\"login\":\"admin@contoso.com\","
                + "\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\",\"azureADOnlyAuthentication\":true}}}")
            .when().put(SERVER_URL);

        assertEquals(202, create.statusCode());
        assertTrue(startEntered.await(2, TimeUnit.SECONDS));
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));
        given()
            .when().get("/devstoreaccount1-sql/servers/asyncserver/connect")
            .then().statusCode(200);
    }

    @Test
    void aPasswordPolicyFailureInsideTheContainerEndsTheOperationAsPasswordNotComplex() throws Exception {
        doThrow(new SqlServerManager.SqlStartupException("PasswordNotComplex", "not complex enough"))
            .when(serverManager).startServer(any());

        Response create = given()
            .contentType("application/json")
            .body(BODY)
            .when().put(SERVER_URL);

        Response failed = awaitFailed(create.header("Location"), Duration.ofSeconds(5));
        assertEquals(400, failed.statusCode());
        assertEquals("PasswordNotComplex", failed.jsonPath().getString("error.code"));
    }

    @Test
    void aPasswordChangeOnAReadyServerIsAppliedInSqlServerBeforeItIsStored() throws Exception {
        Response create = given().contentType("application/json").body(BODY).when().put(SERVER_URL);
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));

        given().contentType("application/json")
            .body(BODY.replace("FlociAz_Strong123!", "Rotated_Strong456!"))
            .when().put(SERVER_URL)
            .then().statusCode(200);

        verify(serverManager).rotateAdminPassword(any(), eq("Rotated_Strong456!"));
        assertEquals("Rotated_Strong456!",
            state.getServer("asyncserver").orElseThrow().administratorLoginPassword());
    }

    @Test
    void aPasswordChangeSqlServerRefusesKeepsTheStoredPassword() throws Exception {
        Response create = given().contentType("application/json").body(BODY).when().put(SERVER_URL);
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));
        doThrow(new SqlServerManager.SqlStartupException("ContainerStartFailed", "refused"))
            .when(serverManager).rotateAdminPassword(any(), any());

        given().contentType("application/json")
            .body(BODY.replace("FlociAz_Strong123!", "Rotated_Strong456!"))
            .when().put(SERVER_URL)
            .then().statusCode(500)
            .body("error.code", equalTo("ContainerStartFailed"));

        assertEquals("FlociAz_Strong123!",
            state.getServer("asyncserver").orElseThrow().administratorLoginPassword());
    }

    @Test
    void aDatabaseOnAReadyServerIsCreatedAndDroppedInSqlServer() throws Exception {
        Response create = given().contentType("application/json").body(BODY).when().put(SERVER_URL);
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));
        String database = SERVER_URL.replace("?", "/databases/appdb?");

        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put(database).then().statusCode(201);
        verify(serverManager).createDatabase(any(), eq("appdb"));

        given().when().delete(database).then().statusCode(204);
        verify(serverManager).dropDatabase(any(), eq("appdb"));
    }

    @Test
    void aDatabaseSqlServerRefusesIsNotStored() throws Exception {
        Response create = given().contentType("application/json").body(BODY).when().put(SERVER_URL);
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));
        doThrow(new SqlServerManager.SqlStartupException("ContainerStartFailed", "refused"))
            .when(serverManager).createDatabase(any(), eq("appdb"));
        String database = SERVER_URL.replace("?", "/databases/appdb?");

        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put(database).then().statusCode(500);
        given().when().get(database).then().statusCode(404);
    }

    @Test
    void aDeleteWaitsForAPutStillCreatingTheDatabaseAndLeavesNoRecord() throws Exception {
        Response create = given().contentType("application/json").body(BODY).when().put(SERVER_URL);
        releaseStart.countDown();
        awaitSucceeded(create.header("Location"), Duration.ofSeconds(5));
        String database = SERVER_URL.replace("?", "/databases/appdb?");
        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put(database).then().statusCode(201);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        doAnswer(invocation -> {
            creating.countDown();
            assertTrue(releaseCreate.await(5, TimeUnit.SECONDS), "the create was never released");
            return null;
        }).when(serverManager).createDatabase(any(), eq("appdb"));

        CompletableFuture<Integer> put = CompletableFuture.supplyAsync(() -> given()
            .contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(database).statusCode());
        assertTrue(creating.await(5, TimeUnit.SECONDS), "the PUT never reached SQL Server");
        CompletableFuture<Integer> delete = CompletableFuture.supplyAsync(() -> given().delete(database).statusCode());
        assertThrows(TimeoutException.class, () -> delete.get(300, TimeUnit.MILLISECONDS),
            "the DELETE must wait until the PUT has written its record");

        releaseCreate.countDown();
        assertEquals(200, put.get(10, TimeUnit.SECONDS));
        assertEquals(204, delete.get(10, TimeUnit.SECONDS));
        verify(serverManager).dropDatabase(any(), eq("appdb"));
        given().when().get(database).then().statusCode(404);
    }

    private static void awaitSucceeded(String operationLocation, Duration timeout)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Response response = given().when().get(operationLocation);
            if (response.statusCode() == 200) {
                assertEquals("Succeeded", response.jsonPath().getString("status"));
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Provisioning operation did not succeed within " + timeout);
    }

    private static Response awaitFailed(String operationLocation, Duration timeout)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Response response = given().when().get(operationLocation);
            if (response.statusCode() != 202) {
                return response;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Provisioning operation did not fail within " + timeout);
    }

    public static class AsyncManagedProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                "floci-az.services.sql.data-plane.provider", "managed",
                "floci-az.services.sql.accept-eula", "Y");
        }
    }
}
