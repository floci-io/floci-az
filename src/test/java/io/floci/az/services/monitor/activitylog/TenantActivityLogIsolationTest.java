package io.floci.az.services.monitor.activitylog;

import io.floci.az.services.entra.EntraStore;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.isOneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tenant and management-group Activity Logs pass the ARM gate, so strict token validation refuses them as it
 * refuses the subscription's, and each holds only its caller's tenant's entries: two tenants with same-named
 * management groups read their own.
 */
@QuarkusTest
@TestProfile(TenantActivityLogIsolationTest.StrictTwoTenants.class)
@DisplayName("Activity Log: the tenant and management-group lists are gated and per tenant")
class TenantActivityLogIsolationTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String OTHER_TENANT = "77777777-0000-0000-0000-0000000000a1";
    private static final String OTHER_SUBSCRIPTION = "77777777-1111-0000-0000-0000000000a1";
    private static final String MG = "/providers/Microsoft.Management/managementGroups/mg-shared";
    private static final String VALUES = "/providers/Microsoft.Insights/eventtypes/management/values";

    public static class StrictTwoTenants implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.parity-overrides.strict-tokens", "true",
                "floci-az.tenants[0].id", OTHER_TENANT,
                "floci-az.tenants[0].display-name", "Other tenant",
                "floci-az.tenants[0].default-domain", "other.example",
                "floci-az.subscriptions[0].id", OTHER_SUBSCRIPTION,
                "floci-az.subscriptions[0].tenant-id", OTHER_TENANT);
        }
    }

    private String since;

    @BeforeEach
    void reset() {
        given().when().post("/_admin/reset").then().statusCode(204);
        since = Instant.now().minusSeconds(60).toString();
    }

    private static String token(String tenant) {
        return given().contentType("application/x-www-form-urlencoded").formParam("grant_type", "client_credentials")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID).formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", "https://management.azure.com/.default")
                .post("/" + tenant + "/oauth2/v2.0/token").then().statusCode(200).extract().path("access_token");
    }

    private static void createGroup(String token, String displayName) {
        given().auth().oauth2(token).contentType("application/json")
                .body("{\"properties\": {\"displayName\": \"" + displayName + "\"}}")
                .when().put(MG + "?api-version=2021-04-01").then().statusCode(isOneOf(200, 201, 202));
    }

    private JsonPath list(String token, String path, String apiVersion) {
        return given().auth().oauth2(token).queryParam("api-version", apiVersion)
                .queryParam("$filter", "eventTimestamp ge '" + since + "'")
                .when().get(path).then().statusCode(200).extract().jsonPath();
    }

    @Test
    void bothListsRefuseAMissingOrInvalidTokenAndServeAValidOne() {
        for (String path : List.of(VALUES, MG + VALUES)) {
            given().queryParam("api-version", "2017-03-01-preview").queryParam("$filter", "eventTimestamp ge '" + since + "'")
                    .when().get(path).then().statusCode(401);
            given().header("Authorization", "Bearer not-a-token").queryParam("api-version", "2017-03-01-preview")
                    .queryParam("$filter", "eventTimestamp ge '" + since + "'")
                    .when().get(path).then().statusCode(401);
            list(token(TENANT), path, "2017-03-01-preview");
        }
    }

    @Test
    void eachTenantReadsOnlyItsOwnEntriesEvenForSameNamedGroups() {
        String mine = token(TENANT);
        String theirs = token(OTHER_TENANT);
        createGroup(mine, "Mine");
        createGroup(theirs, "Theirs");

        for (String path : List.of(VALUES, MG + VALUES)) {
            JsonPath own = list(mine, path, "2017-03-01-preview");
            JsonPath other = list(theirs, path, "2017-03-01-preview");
            assertEquals(2, own.getList("value").size(), path + ": the begin and end entries of my group's write");
            assertEquals(2, other.getList("value").size(), path + ": the begin and end entries of theirs");
            assertTrue(own.getList("value.tenantId").stream().allMatch(TENANT::equals), path);
            assertTrue(other.getList("value.tenantId").stream().allMatch(OTHER_TENANT::equals), path);
        }
    }
}
