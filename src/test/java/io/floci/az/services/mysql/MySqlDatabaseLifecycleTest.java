package io.floci.az.services.mysql;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Databases of a container-backed flexible server are created and dropped in the running container, under the
 * spelling they were first created with, and come back when a restored server's container starts. The container
 * manager is mocked, so no Docker is needed.
 */
@QuarkusTest
@DisplayName("MySQL databases reach the running container")
class MySqlDatabaseLifecycleTest {

    private static final String BASE = "/subscriptions/mysql-db-sub/resourceGroups/mysql-db-rg"
            + "/providers/Microsoft.DBforMySQL/flexibleServers/";
    private static final String API = "?api-version=2023-06-30";
    private static final String SERVER_BODY = "{\"location\":\"eastus\","
            + "\"sku\":{\"name\":\"Standard_B1ms\",\"tier\":\"Burstable\"},"
            + "\"properties\":{\"administratorLogin\":\"myadmin\","
            + "\"administratorLoginPassword\":\"Original_Strong123!\",\"version\":\"8.0.21\"}}";
    private static final String DATABASE_BODY = "{\"properties\":{\"charset\":\"utf8mb4\"}}";

    @InjectMock
    MySqlServerManager serverManager;

    @Inject
    MySqlState state;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        doAnswer(invocation -> ((MySqlState.ServerEntry) invocation.getArgument(0))
                .withContainer("cid-db-mysql", 3306, "localhost"))
                .when(serverManager).startServer(any());
        given().contentType("application/json").body(SERVER_BODY)
                .when().put(BASE + "db-mysql" + API).then().statusCode(201);
    }

    @Test
    void aDatabaseIsCreatedAndDroppedUnderTheSpellingItWasCreatedWith() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mysql/databases/AppDb" + API).then().statusCode(201);
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mysql/databases/appdb" + API).then().statusCode(200);

        verify(serverManager, times(2)).createDatabase(any(), eq("AppDb"));

        given().when().delete(BASE + "db-mysql/databases/APPDB" + API).then().statusCode(204);

        verify(serverManager).dropDatabase(any(), eq("AppDb"));
    }

    @Test
    void aDatabaseTheContainerRefusesIsNotStored() {
        doThrow(new RuntimeException("Creating database 'broken' failed"))
                .when(serverManager).createDatabase(any(), eq("broken"));

        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mysql/databases/broken" + API).then().statusCode(500);

        given().when().get(BASE + "db-mysql/databases/broken" + API).then().statusCode(404);
    }

    @Test
    void aRestoredServerRecreatesItsDatabasesWhenItsContainerStarts() {
        given().contentType("application/json").body(DATABASE_BODY)
                .when().put(BASE + "db-mysql/databases/appdb" + API).then().statusCode(201);
        // What a restart with persistent storage leaves: the server and its databases, no container.
        MySqlState.ServerEntry stored = state.getServer("db-mysql").orElseThrow();
        state.putServer(stored.withContainer(null, 0, null));

        given().when().get("/devstoreaccount1-mysql/flexibleServers/db-mysql/connect").then().statusCode(200);

        verify(serverManager, times(2)).createDatabase(any(), eq("appdb"));
    }
}
