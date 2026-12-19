package io.floci.az.services.monitor;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.isOneOf;

/**
 * The storage export under {@code parity-overrides.strict-storage-access}: Azure Monitor writes to the setting's
 * account as a trusted service, which the account's resource logs report as Shared Key authorization, so the
 * export's writes pass the credential check that every client request goes through.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
@DisplayName("Monitor: the Activity Log exported to a storage account under strict storage access")
class ActivityLogStorageExportStrictTest {

    private static final String SUB_ID = "00000000-0000-0000-0000-00000000abce";
    private static final String SUB = "/subscriptions/" + SUB_ID;
    private static final String RG = SUB + "/resourceGroups/rg-blob-export-strict";
    private static final String ACCOUNT = "saactivitystrict";
    private static final String SA = RG + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final String SETTING = SUB + "/providers/Microsoft.Insights/diagnosticSettings/to-storage";

    @BeforeEach
    void reset() {
        given().when().post("/_admin/reset").then().statusCode(204);
        given().contentType("application/json").body("{\"location\": \"eastus\"}")
                .when().put(RG + "?api-version=2021-04-01").then().statusCode(isOneOf(200, 201));
    }

    @Test
    void entriesAreArchivedWhenEveryClientRequestNeedsACredential() {
        given().contentType("application/json")
                .body("{\"properties\": {\"storageAccountId\": \"" + SA
                        + "\", \"logs\": [{\"category\": \"Administrative\", \"enabled\": true}]}}")
                .when().put(SETTING + "?api-version=2021-05-01-preview").then().statusCode(200);
        given().header("x-ms-correlation-request-id", "corr-strict").contentType("application/json")
                .body("{\"location\": \"eastus\", \"kind\": \"StorageV2\", \"sku\": {\"name\": \"Standard_LRS\"}}")
                .when().put(SA + "?api-version=2023-01-01").then().statusCode(isOneOf(200, 201));

        String container = "/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER;
        given().queryParam("restype", "container").queryParam("comp", "list")
                .when().get(container).then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
        String token = tokenFor("https://storage.azure.com");
        String listing = given().auth().oauth2(token)
                .queryParam("restype", "container").queryParam("comp", "list")
                .when().get(container).then().statusCode(200)
                .body(containsString("<Name>resourceId=/SUBSCRIPTIONS/" + SUB_ID.toUpperCase()))
                .extract().asString();
        String blob = listing.replaceFirst("(?s).*<Name>(resourceId=[^<]+)</Name>.*", "$1");
        given().auth().oauth2(token).when().get(container + "/" + blob).then().statusCode(200)
                .body(containsString("\"correlationId\":\"corr-strict\""));
    }
}
