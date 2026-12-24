package io.floci.az.services.mysql;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * Tests for the {@code AzureADAdministrators} sub-resource on MySQL Flexible Server.
 *
 * <p>MySQL always has at most one Entra administrator, always named {@code "ActiveDirectory"}.
 * Properties use {@code login} + {@code sid} (not PostgreSQL's {@code principalName} + {@code objectId}).
 *
 * <p>Real Azure ref: <a href="https://learn.microsoft.com/en-us/rest/api/mysql/azure-ad-administrators/list-by-server">
 * AzureADAdministrators — List By Server (2024-12-30)</a>
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
@DisplayName("MySQL flexible servers: Microsoft Entra administrators")
class MySqlEntraAdminTest {

    private static final String BASE = "/subscriptions/sub-mysql-entra/resourceGroups/rg-mysql-entra"
        + "/providers/Microsoft.DBforMySQL/flexibleServers/";
    private static final String API     = "?api-version=2023-12-30";
    private static final String TENANT  = "11111111-1111-1111-1111-111111111111";
    private static final String SID     = "22222222-2222-2222-2222-222222222222";
    private static final String UMI     = "/subscriptions/sub-mysql-entra/resourceGroups/rg-mysql-entra"
        + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/my-umi";

    private static final String SERVER_BODY =
        "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard_B1ms\",\"tier\":\"Burstable\"},"
        + "\"properties\":{\"version\":\"8.0.21\",\"administratorLogin\":\"mysqladmin\","
        + "\"administratorLoginPassword\":\"Strong_Pass123!\"}}";

    private static final String ADMIN_BODY =
        "{\"properties\":{\"administratorType\":\"ActiveDirectory\","
        + "\"login\":\"alice@contoso.com\","
        + "\"sid\":\"" + SID + "\","
        + "\"tenantId\":\"" + TENANT + "\","
        + "\"identityResourceId\":\"" + UMI + "\"}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    @DisplayName("GET administrators on a fresh server returns empty list")
    void listOnFreshServerReturnsEmptyList() {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "fresh" + API).then().statusCode(201);

        given().when().get(BASE + "fresh/administrators" + API)
            .then().statusCode(200)
            .body("value", hasSize(0));
    }

    @Test
    @DisplayName("PUT administrator stores it; GET returns it; DELETE removes it")
    void administratorLifecycle() {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "withadmin" + API).then().statusCode(201);

        String adminUrl = BASE + "withadmin/administrators/ActiveDirectory" + API;

        // GET before create → 404
        given().when().get(adminUrl)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));

        // PUT → 202, correct shape
        given().contentType("application/json").body(ADMIN_BODY)
            .when().put(adminUrl)
            .then().statusCode(202)
            .body("name",                    equalTo("ActiveDirectory"))
            .body("type",                    equalTo("Microsoft.DBforMySQL/flexibleServers/administrators"))
            .body("properties.administratorType", equalTo("ActiveDirectory"))
            .body("properties.login",        equalTo("alice@contoso.com"))
            .body("properties.sid",          equalTo(SID))
            .body("properties.tenantId",     equalTo(TENANT))
            .body("properties.identityResourceId", equalTo(UMI));

        // GET → 200, same values
        given().when().get(adminUrl)
            .then().statusCode(200)
            .body("name",             equalTo("ActiveDirectory"))
            .body("properties.login", equalTo("alice@contoso.com"))
            .body("properties.sid",   equalTo(SID));

        // LIST → one entry
        given().when().get(BASE + "withadmin/administrators" + API)
            .then().statusCode(200).body("value", hasSize(1));

        // DELETE → 204
        given().when().delete(adminUrl).then().statusCode(204);

        // GET after delete → 404
        given().when().get(adminUrl).then().statusCode(404);

        // DELETE again is idempotent → 204
        given().when().delete(adminUrl).then().statusCode(204);

        // LIST after delete → empty
        given().when().get(BASE + "withadmin/administrators" + API)
            .then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    @DisplayName("PUT administrator on missing server returns 404")
    void administratorOnMissingServerIsNotFound() {
        given().contentType("application/json").body(ADMIN_BODY)
            .when().put(BASE + "noserver/administrators/ActiveDirectory" + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    @DisplayName("Unknown child path still returns 404 ARM envelope")
    void unknownChildPathReturns404() {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "childtest" + API).then().statusCode(201);

        given().when().get(BASE + "childtest/advancedThreatProtectionSettings/Default" + API)
            .then().statusCode(404);
    }

    @Test
    @DisplayName("PUT replaces the existing administrator")
    void putReplacesExistingAdministrator() {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "replace" + API).then().statusCode(201);

        String adminUrl = BASE + "replace/administrators/ActiveDirectory" + API;

        given().contentType("application/json").body(ADMIN_BODY)
            .when().put(adminUrl).then().statusCode(202);

        String updated = ADMIN_BODY.replace("alice@contoso.com", "bob@contoso.com");
        given().contentType("application/json").body(updated)
            .when().put(adminUrl)
            .then().statusCode(202)
            .body("properties.login", equalTo("bob@contoso.com"));

        given().when().get(adminUrl)
            .then().statusCode(200)
            .body("properties.login", equalTo("bob@contoso.com"));

        given().when().get(BASE + "replace/administrators" + API)
            .then().statusCode(200).body("value", hasSize(1));
    }
}
