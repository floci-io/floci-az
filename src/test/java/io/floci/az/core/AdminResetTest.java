package io.floci.az.core;

import io.floci.az.services.entra.EntraStore;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;

@QuarkusTest
@DisplayName("/_floci/state/reset — every state-holding service self-registers via Resettable")
class AdminResetTest {

    private static final String APIM_SERVICE =
            "/subscriptions/reset-sub/resourceGroups/reset-rg"
                    + "/providers/Microsoft.ApiManagement/service/reset-apim?api-version=2024-05-01";

    @Inject GraphDirectoryStore directoryStore;

    @Test
    void resetClearsGraphMembershipWrittenThroughTheDirectoryStore() {
        String userId = "reset-user-" + UUID.randomUUID();
        directoryStore.put(GraphDirectoryStore.user(directoryStore.defaultTenantId(), userId,
                userId + "@floci-az.local", "reset test user", null));

        given()
          .contentType("application/json")
          .body("{\"@odata.id\": \"https://graph.microsoft.com/v1.0/directoryObjects/" + userId + "\"}")
          .when().post("/v1.0/groups/{id}/members/$ref", EntraStore.DEV_GROUP_OBJECT_ID)
          .then().statusCode(204);

        given()
          .contentType("application/json")
          .body("{}")
          .when().post("/v1.0/users/{id}/getMemberGroups", userId)
          .then().statusCode(200)
          .body("value", hasItem(EntraStore.DEV_GROUP_OBJECT_ID));

        given().when().post("/_floci/state/reset")
          .then().statusCode(200);

        // The directory store didn't self-register as Resettable before: this Graph-written
        // membership (and the user backing it) used to survive a reset.
        given()
          .contentType("application/json")
          .body("{}")
          .when().post("/v1.0/users/{id}/getMemberGroups", userId)
          .then().statusCode(404);

        // the zero-setup dev fixtures must still work after a reset
        given()
          .contentType("application/json")
          .body("{}")
          .when().post("/v1.0/users/{id}/getMemberGroups", EntraStore.DEV_USER_OBJECT_ID)
          .then().statusCode(200)
          .body("value", hasItem(EntraStore.DEV_GROUP_OBJECT_ID));
    }

    @Test
    void resetClearsApimEmailAndAppConfigState() {
        given().contentType("application/json").body("""
                {
                  "location": "eastus",
                  "sku": {"name": "Developer", "capacity": 1},
                  "properties": {"publisherEmail": "admin@example.com", "publisherName": "floci"}
                }
                """)
                .when().put(APIM_SERVICE)
                .then().statusCode(200)
                .body("name", equalTo("reset-apim"));

        given().contentType("application/json")
                .body("{\"value\": \"reset-me\"}")
                .when().put("/devstoreaccount1-appconfig/kv/reset-key?api-version=1.0")
                .then().statusCode(200);

        given().contentType("application/json").body("""
                {
                  "senderAddress": "noreply@reset.test",
                  "content": {"subject": "reset-me", "plainText": "bye"},
                  "recipients": {"to": [{"address": "dev@reset.test"}]}
                }
                """)
                .when().post("/emails:send?api-version=2023-03-31")
                .then().statusCode(202);

        given().when().get("/emailMessages")
                .then().statusCode(200)
                .body("count", greaterThan(0));

        given().when().post("/_floci/state/reset")
                .then().statusCode(200);

        // apim and email were both silently missing from reset before
        // Resettable self-registration.
        given().when().get(APIM_SERVICE)
                .then().statusCode(404);

        given().when().get("/emailMessages")
                .then().statusCode(200)
                .body("count", equalTo(0));

        given().when().get("/devstoreaccount1-appconfig/kv/reset-key?api-version=1.0")
                .then().statusCode(404);
    }

    @Test
    void resetClearsSearchServicesAndFreesTheirNames() {
        String service = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-reset"
                + "/providers/Microsoft.Search/searchServices/reset-search?api-version=2025-05-01";
        String body = "{\"location\": \"eastus\", \"sku\": {\"name\": \"basic\"}}";
        given().contentType("application/json").body(body).when().put(service).then().statusCode(201);

        given().when().post("/_floci/state/reset")
                .then().statusCode(200);

        given().when().get(service).then().statusCode(404);
        // 201, not 200: the service is new again, and its global name was released with it.
        given().contentType("application/json").body(body).when().put(service).then().statusCode(201);
    }

    @Test
    void resetClearsIotHubsAndFreesTheirNames() {
        String hub = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-reset"
                + "/providers/Microsoft.Devices/IotHubs/reset-hub?api-version=2023-06-30";
        String body = "{\"location\": \"eastus\", \"sku\": {\"name\": \"S1\"}}";
        given().contentType("application/json").body(body).when().put(hub).then().statusCode(201);

        given().when().post("/_floci/state/reset")
                .then().statusCode(200);

        given().when().get(hub).then().statusCode(404);
        given().contentType("application/json").body(body).when().put(hub).then().statusCode(201);
    }

    @Test
    void resetClearsDataFactoriesAndFreesTheirNames() {
        String factories = "/providers/Microsoft.DataFactory/factories/reset-adf";
        String factory = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-reset" + factories;
        String api = "?api-version=2018-06-01";
        String body = "{\"location\": \"eastus\"}";
        given().contentType("application/json").body(body).when().put(factory + api).then().statusCode(200);

        given().when().post("/_floci/state/reset")
                .then().statusCode(200);

        given().when().get(factory + api).then().statusCode(404);
        // Another resource group can take the name: a create of a factory answers 200 as an update does.
        given().contentType("application/json").body(body)
                .when().put("/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-reset-2" + factories
                        + api)
                .then().statusCode(200);
    }

    @Test
    void resetClearsRecoveryServicesVaultsAndTheirPolicies() {
        String vault = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-reset"
                + "/providers/Microsoft.RecoveryServices/vaults/reset-rsv";
        String api = "?api-version=2025-08-01";
        String policyApi = "?api-version=2024-10-01";
        String body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"},"
                + "\"properties\":{\"publicNetworkAccess\":\"Enabled\"}}";
        given().contentType("application/json").body(body).when().put(vault + api).then().statusCode(201);
        given().when().delete(vault + "/backupPolicies/EnhancedPolicy" + policyApi).then().statusCode(200);

        given().when().post("/_floci/state/reset")
                .then().statusCode(200);

        given().when().get(vault + api).then().statusCode(404);
        // The new vault has all its default policies again.
        given().contentType("application/json").body(body).when().put(vault + api).then().statusCode(201);
        given().when().get(vault + "/backupPolicies/EnhancedPolicy" + policyApi).then().statusCode(200);
    }
}
