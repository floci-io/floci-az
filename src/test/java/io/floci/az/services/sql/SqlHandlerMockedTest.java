package io.floci.az.services.sql;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Verifies the deprecated {@code mocked=true} alias still selects the control-plane-only provider.
 */
@QuarkusTest
@TestProfile(SqlHandlerMockedTest.MockedProfile.class)
@DisplayName("SqlHandler — legacy mocked mode compatibility")
@SuppressWarnings("unused")
class SqlHandlerMockedTest {

    public static class MockedProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.sql.mocked", "true");
        }
    }

    private static final String SUB  = "test-sub-sql-mocked";
    private static final String RG   = "test-rg-sql-mocked";
    private static final String BASE = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                                     + "/providers/Microsoft.Sql";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    @DisplayName("PUT server returns 201 with state=Ready and no EULA error")
    void putServerMockedReturnsReady() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(BASE + "/servers/mockedserver?api-version=2021-11-01")
            .then().statusCode(201)
            .body("name", equalTo("mockedserver"))
            .body("properties.state", equalTo("Ready"))
            .body("properties.fullyQualifiedDomainName",
                equalTo("mockedserver.database.windows.net"))
            .body("properties", not(hasKey("localPort")));
    }

    @Test
    @DisplayName("created server is listable and gettable")
    void createdServerVisible() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(BASE + "/servers/listme?api-version=2021-11-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/servers/listme?api-version=2021-11-01")
            .then().statusCode(200)
            .body("properties.state", equalTo("Ready"));

        given()
            .when().get(BASE + "/servers?api-version=2021-11-01")
            .then().statusCode(200)
            .body("value", hasSize(1));
    }

    @Test
    @DisplayName("master database auto-created on mocked server")
    void masterDatabaseAutoCreated() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(BASE + "/servers/dbhost?api-version=2021-11-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/servers/dbhost/databases/master?api-version=2021-11-01")
            .then().statusCode(200);
    }

    @Test
    @DisplayName("Servers appear in the resource-group and subscription /resources indexes")
    void serverAppearsInResourceIndexes() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(BASE + "/servers/sql-idx?api-version=2021-11-01")
            .then().statusCode(201);

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG
                        + "/resources?api-version=2021-04-01")
            .then().statusCode(200)
            .body("value.find { it.name == 'sql-idx' }.type", equalTo("Microsoft.Sql/servers"));

        given().when().get("/subscriptions/" + SUB + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'sql-idx' }.type", equalTo("Microsoft.Sql/servers"));
    }

    @Test
    @DisplayName("a resource group named default lists only its own servers")
    void aGroupNamedDefaultListsOnlyItsOwnServers() {
        String inDefault = "/subscriptions/" + SUB + "/resourceGroups/default/providers/Microsoft.Sql";
        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(BASE + "/servers/elsewhere" + "?api-version=2021-11-01")
            .then().statusCode(201);
        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{"
                + "\"administratorLogin\":\"sa\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"}}")
            .when().put(inDefault + "/servers/indefault" + "?api-version=2021-11-01")
            .then().statusCode(201);

        given().when().get(inDefault + "/servers" + "?api-version=2021-11-01")
            .then().statusCode(200)
            .body("value.name", contains("indefault"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.Sql/servers" + "?api-version=2021-11-01")
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("elsewhere", "indefault"));
    }
}
