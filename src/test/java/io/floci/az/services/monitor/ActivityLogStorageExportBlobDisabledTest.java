package io.floci.az.services.monitor;

import io.floci.az.services.blob.BlobServiceHandler;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.isOneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With {@code floci-az.services.blob.enabled=false}, the storage destination of the Activity Log export writes
 * nothing, and the setting's other destinations still receive the entry.
 */
@QuarkusTest
@TestProfile(ActivityLogStorageExportBlobDisabledTest.BlobDisabledProfile.class)
@DisplayName("Monitor: the Activity Log storage export with Blob Storage disabled")
class ActivityLogStorageExportBlobDisabledTest {

    public static class BlobDisabledProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.blob.enabled", "false");
        }
    }

    private static final String SUB_ID = "00000000-0000-0000-0000-00000000abcf";
    private static final String SUB = "/subscriptions/" + SUB_ID;
    private static final String RG = SUB + "/resourceGroups/rg-blob-disabled";
    private static final String ACCOUNT = "sablobdisabled";
    private static final String SA = RG + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final String WORKSPACE = RG + "/providers/Microsoft.OperationalInsights/workspaces/ws-blob-disabled";
    private static final String SETTING = SUB + "/providers/Microsoft.Insights/diagnosticSettings/to-both";

    @Inject
    BlobServiceHandler blobs;

    private String customerId;

    @BeforeEach
    void reset() {
        given().when().post("/_admin/reset").then().statusCode(204);
        given().contentType("application/json").body("{\"location\": \"eastus\"}")
                .when().put(RG + "?api-version=2021-04-01").then().statusCode(isOneOf(200, 201));
        customerId = given().contentType("application/json").body("{\"location\": \"eastus\", \"properties\": {}}")
                .when().put(WORKSPACE + "?api-version=2023-09-01").then().statusCode(isOneOf(200, 201))
                .extract().path("properties.customerId");
    }

    @Test
    void theStorageDestinationIsSkippedAndTheWorkspaceStillReceivesTheEntry() {
        given().contentType("application/json")
                .body("{\"properties\": {\"storageAccountId\": \"" + SA + "\", \"workspaceId\": \"" + WORKSPACE
                        + "\", \"logs\": [{\"category\": \"Administrative\", \"enabled\": true}]}}")
                .when().put(SETTING + "?api-version=2021-05-01-preview").then().statusCode(200);

        given().header("x-ms-correlation-request-id", "corr-blob-disabled").contentType("application/json")
                .body("{\"location\": \"eastus\", \"kind\": \"StorageV2\", \"sku\": {\"name\": \"Standard_LRS\"}}")
                .when().put(SA + "?api-version=2023-01-01").then().statusCode(isOneOf(200, 201));

        assertTrue(blobs.listBlobs(ACCOUNT, ActivityLogStorageExport.CONTAINER, null).isEmpty(),
                "no blob is written while Blob Storage is disabled");
        List<List<Object>> rows = given().contentType("application/json")
                .body(Map.of("query", "AzureActivity | where CorrelationId == 'corr-blob-disabled'"))
                .when().post("/v1/workspaces/" + customerId + "/query").then().statusCode(200)
                .extract().jsonPath().getList("tables[0].rows");
        assertEquals(2, rows.size(), "the write's start and success reach the workspace");
    }
}
