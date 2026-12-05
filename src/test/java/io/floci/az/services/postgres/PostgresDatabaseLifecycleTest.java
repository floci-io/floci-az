package io.floci.az.services.postgres;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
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
}
