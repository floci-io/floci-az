package io.floci.az.services.arm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.isEmptyOrNullString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@DisplayName("ARM storage accounts")
class ArmStorageAccountTest {

    /** Deleting the shared default account closes it for writes, which must not outlast the test. */
    @AfterEach
    void reopenTheDefaultAccount() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void rejectsInvalidStorageAccountName() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-invalid-name/resourceGroups/rg-name-owner"
                    + "/providers/Microsoft.Storage/storageAccounts/flociupper1703?api-version=2023-01-01")
            .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-invalid-name/resourceGroups/rg-invalid-name"
                    + "/providers/Microsoft.Storage/storageAccounts/FlociUpper1703?api-version=2023-01-01")
            .then()
            .statusCode(400)
            .body("error.code", equalTo("AccountNameInvalid"))
            .body("error.message", equalTo("FlociUpper1703 is not a valid storage account name. "
                    + "Storage account name must be between 3 and 24 characters in length "
                    + "and use numbers and lower-case letters only."));
    }

    @Test
    void storageAccountPrimaryEndpointsIncludeDfs() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-cred-vending/resourceGroups/rg-cred-vending"
                    + "/providers/Microsoft.Storage/storageAccounts/credvendingacct?api-version=2023-01-01")
            .then()
            .statusCode(200)
            .body("properties.primaryEndpoints.blob",
                    equalTo("http://credvendingacct.blob.core.windows.net/"))
            .body("properties.primaryEndpoints.dfs",
                    equalTo("http://credvendingacct.dfs.core.windows.net/"));
    }

    @Test
    void storageAccountHierarchicalNamespaceControlsDfsAccessControl() {
        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": true}
                    }
                    """)
            .when().put("/subscriptions/sub-hns/resourceGroups/rg-hns"
                    + "/providers/Microsoft.Storage/storageAccounts/armhnsaccount?api-version=2023-01-01")
            .then()
            .statusCode(200)
            .body("properties.isHnsEnabled", equalTo(true));

        given().put("/armhnsaccount/hns-filesystem?restype=container");
        given()
            .header("Host", "armhnsaccount.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/hns-filesystem")
            .then()
            .statusCode(200)
            .header("x-ms-acl", not(isEmptyOrNullString()));

        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": false}
                    }
                    """)
            .when().put("/subscriptions/sub-hns/resourceGroups/rg-hns"
                    + "/providers/Microsoft.Storage/storageAccounts/armflataccount?api-version=2023-01-01")
            .then()
            .statusCode(200)
            .body("properties.isHnsEnabled", equalTo(false));

        given().put("/armflataccount/flat-filesystem?restype=container");
        given()
            .header("Host", "armflataccount.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/flat-filesystem")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", equalTo("HierarchicalNamespaceNotEnabled"));
    }

    @Test
    void storageAccountHierarchicalNamespaceCannotBeChanged() {
        String path = "/subscriptions/sub-immutable/resourceGroups/rg-immutable"
                + "/providers/Microsoft.Storage/storageAccounts/immutablehns?api-version=2023-01-01";

        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": true}
                    }
                    """)
            .when().put(path)
            .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": false}
                    }
                    """)
            .when().put(path)
            .then()
            .statusCode(400)
            .body("error.code", equalTo("AccountPropertyCannotBeUpdated"))
            .body("error.message", equalTo("The property 'isHnsEnabled' was specified in the input, but it cannot "
                    + "be updated as it is read-only. For more information, see - "
                    + "https://aka.ms/storageaccountupdate"));

        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": true}
                    }
                    """)
            .when().put(path)
            .then()
            .statusCode(200)
            .body("properties.isHnsEnabled", equalTo(true));

        String flatPath = "/subscriptions/sub-immutable/resourceGroups/rg-immutable"
                + "/providers/Microsoft.Storage/storageAccounts/immutableflat?api-version=2023-01-01";
        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": false}
                    }
                    """)
            .when().put(flatPath)
            .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": true}
                    }
                    """)
            .when().put(flatPath)
            .then()
            .statusCode(400)
            .body("error.code", equalTo("AccountPropertyCannotBeUpdated"));
    }

    @Test
    void deletingMissingStorageAccountDoesNotChangeConfiguredHierarchicalNamespace() {
        given().put("/devstoreaccount1/delete-missing-filesystem?restype=container");

        given()
            .when().delete("/subscriptions/sub-missing/resourceGroups/rg-missing"
                    + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1?api-version=2023-01-01")
            .then()
            .statusCode(200);

        given()
            .header("Host", "devstoreaccount1.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/delete-missing-filesystem")
            .then()
            .statusCode(200);
    }

    @Test
    void deletingStorageAccountRestoresConfiguredHierarchicalNamespace() {
        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": false}
                    }
                    """)
            .when().put("/subscriptions/sub-configured/resourceGroups/rg-configured"
                    + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1?api-version=2023-01-01")
            .then()
            .statusCode(200)
            .body("properties.isHnsEnabled", equalTo(false));

        given().put("/devstoreaccount1/configured-filesystem?restype=container");
        given()
            .header("Host", "devstoreaccount1.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/configured-filesystem")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", equalTo("HierarchicalNamespaceNotEnabled"));

        given()
            .when().delete("/subscriptions/sub-configured/resourceGroups/rg-other"
                    + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1?api-version=2023-01-01")
            .then()
            .statusCode(200);

        given()
            .header("Host", "devstoreaccount1.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/configured-filesystem")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", equalTo("HierarchicalNamespaceNotEnabled"));

        given()
            .when().delete("/subscriptions/sub-configured/resourceGroups/rg-configured"
                    + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1?api-version=2023-01-01")
            .then()
            .statusCode(200);

        // The delete took the filesystem and closed the account for writes. The namespace is checked before the
        // filesystem, so a 404 rather than the 400 above shows that the configured namespace is back.
        given()
            .header("Host", "devstoreaccount1.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/configured-filesystem")
            .then()
            .statusCode(404)
            .header("x-ms-error-code", equalTo("FilesystemNotFound"));
    }

    @Test
    void resetClearsHierarchicalNamespaceOverrides() {
        given()
            .contentType("application/json")
            .body("""
                    {
                      "location": "eastus",
                      "properties": {"isHnsEnabled": true}
                    }
                    """)
            .when().put("/subscriptions/sub-reset/resourceGroups/rg-reset"
                    + "/providers/Microsoft.Storage/storageAccounts/resetaccount?api-version=2023-01-01")
            .then()
            .statusCode(200);

        given().put("/resetaccount/reset-filesystem?restype=container");
        given()
            .header("Host", "resetaccount.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/reset-filesystem")
            .then()
            .statusCode(200);

        given().post("/_floci/state/reset").then().statusCode(200);

        given()
            .when().get("/subscriptions/sub-reset/resourceGroups/rg-reset"
                    + "/providers/Microsoft.Storage/storageAccounts/resetaccount?api-version=2023-01-01")
            .then()
            .statusCode(404);

        given().put("/resetaccount/reset-filesystem?restype=container");
        given()
            .header("Host", "resetaccount.dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/reset-filesystem")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", equalTo("HierarchicalNamespaceNotEnabled"));
    }

    @Test
    void invalidStorageAccountNameIsReportedUnavailable() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-name/resourceGroups/rg-name"
                    + "/providers/Microsoft.Storage/storageAccounts/flociupper1704?api-version=2023-01-01")
            .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"name\":\"FlociUpper1704\",\"type\":\"Microsoft.Storage/storageAccounts\"}")
            .when().post("/subscriptions/sub-name/providers/Microsoft.Storage/checkNameAvailability"
                    + "?api-version=2023-01-01")
            .then()
            .statusCode(200)
            .body("nameAvailable", equalTo(false))
            .body("reason", equalTo("AccountNameInvalid"))
            .body("message", equalTo("FlociUpper1704 is not a valid storage account name. Storage account name "
                    + "must be between 3 and 24 characters in length and use numbers and lower-case letters only."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Microsoft.Storage/checkNameAvailability", "Microsoft.Storage/checknameavailability",
            "microsoft.storage/CHECKNAMEAVAILABILITY"})
    void storageNameCheckIgnoresPathCasing(String operation) {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-case/resourceGroups/rg-case"
                    + "/providers/Microsoft.Storage/storageAccounts/casecheckstore?api-version=2023-01-01")
            .then()
            .statusCode(200);

        checkName(operation, "casecheckstore", "Microsoft.Storage/storageAccounts")
            .body("nameAvailable", equalTo(false))
            .body("reason", equalTo("AlreadyExists"))
            .body("message", equalTo("The storage account named casecheckstore is already taken."));
        checkName(operation, "casecheckfree", "Microsoft.Storage/storageAccounts")
            .body("nameAvailable", equalTo(true));
        checkName(operation, "CaseCheckUpper", "Microsoft.Storage/storageAccounts")
            .body("nameAvailable", equalTo(false))
            .body("reason", equalTo("AccountNameInvalid"));
    }

    /** Each case creates its own vault, so its PUT is a create and answers exactly 201. */
    @ParameterizedTest
    @CsvSource({"Microsoft.KeyVault/checkNameAvailability, case-check-kv-1",
            "microsoft.keyvault/checkNameAvailability, case-check-kv-2",
            "Microsoft.KeyVault/checknameavailability, case-check-kv-3"})
    void vaultNameCheckIgnoresPathCasing(String operation, String vaultName) {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"tenantId\":\"00000000-0000-0000-0000-000000000002\","
                    + "\"sku\":{\"family\":\"A\",\"name\":\"standard\"}}}")
            .when().put("/subscriptions/sub-case/resourceGroups/rg-case"
                    + "/providers/Microsoft.KeyVault/vaults/" + vaultName + "?api-version=2023-07-01")
            .then()
            .statusCode(201);

        checkName(operation, vaultName, "Microsoft.KeyVault/vaults")
            .body("nameAvailable", equalTo(false))
            .body("reason", equalTo("AlreadyExists"))
            .body("message", equalTo("The vault name '" + vaultName + "' is already in use."));
        checkName(operation, "case-check-free", "Microsoft.KeyVault/vaults")
            .body("nameAvailable", equalTo(true));
    }

    @Test
    void lowercaseWebNameCheckIsAnswered() {
        checkName("Microsoft.Web/checknameavailability", "case-check-site", "Microsoft.Web/sites")
            .body("nameAvailable", equalTo(true));
    }

    private static ValidatableResponse checkName(String operation, String name, String type) {
        return given()
            .contentType("application/json")
            .body("{\"name\":\"" + name + "\",\"type\":\"" + type + "\"}")
            .when().post("/subscriptions/sub-case-check/providers/" + operation + "?api-version=2023-01-01")
            .then()
            .statusCode(200);
    }

    @Test
    void tagsSentOnPutAreStoredAndAPatchReplacesThem() {
        String account = "/subscriptions/sub-tags/resourceGroups/rg-tags/providers/Microsoft.Storage/storageAccounts/"
            + "taggedacct?api-version=2023-01-01";
        given().contentType("application/json").body("{\"location\":\"eastus\",\"tags\":{\"env\":\"test\"}}")
            .when().put(account).then().statusCode(200).body("tags.env", equalTo("test"));
        given().when().get(account).then().statusCode(200).body("tags.env", equalTo("test"));
        given().when().get("/subscriptions/sub-tags/resourceGroups/rg-tags/providers/Microsoft.Storage/storageAccounts"
                + "?api-version=2023-01-01")
            .then().statusCode(200).body("value[0].tags.env", equalTo("test"));

        given().contentType("application/json").body("{\"tags\":{\"team\":\"data\"}}")
            .when().patch(account).then().statusCode(200)
            .body("tags.team", equalTo("data"))
            .body("tags.env", nullValue())
            .body("properties.provisioningState", equalTo("Succeeded"));
        given().when().get(account).then().statusCode(200).body("tags.team", equalTo("data"));

        given().contentType("application/json").body("{\"properties\":{}}")
            .when().patch(account).then().statusCode(200).body("tags.team", equalTo("data"));
    }

    @Test
    void anAccountCreatedWithoutTagsHasNoneAndAPatchOfAMissingAccountIs404() {
        String base = "/subscriptions/sub-tags/resourceGroups/rg-tags/providers/Microsoft.Storage/storageAccounts/";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(base + "untaggedacct?api-version=2023-01-01").then().statusCode(200).body("tags", nullValue());
        given().contentType("application/json").body("{\"tags\":{}}")
            .when().patch(base + "missingacct?api-version=2023-01-01").then().statusCode(404);
    }

    @Test
    void aPatchMergesTheSkuAndTheUpdatablePropertiesItNames() {
        String account = "/subscriptions/sub-patch/resourceGroups/rg-patch/providers/Microsoft.Storage/"
                + "storageAccounts/patchacct?api-version=2025-08-01";
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"kind\":\"StorageV2\",\"sku\":{\"name\":\"Standard_LRS\"},"
                    + "\"tags\":{\"env\":\"test\"},"
                    + "\"properties\":{\"minimumTlsVersion\":\"TLS1_0\",\"allowBlobPublicAccess\":true}}")
            .when().put(account).then().statusCode(200);

        given().contentType("application/json")
            .body("{\"sku\":{\"name\":\"Premium_LRS\"},"
                    + "\"properties\":{\"minimumTlsVersion\":\"TLS1_2\",\"isHnsEnabled\":true,"
                    + "\"provisioningState\":\"Failed\","
                    + "\"encryption\":{\"services\":{\"queue\":{\"keyType\":\"Service\"}}}}}")
            .when().patch(account).then().statusCode(200)
            .body("sku.name", equalTo("Premium_LRS"))
            .body("sku.tier", equalTo("Premium"))
            .body("tags.env", equalTo("test"))
            .body("properties.minimumTlsVersion", equalTo("TLS1_2"))
            .body("properties.allowBlobPublicAccess", equalTo(true))
            .body("properties.isHnsEnabled", equalTo(false))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.encryption.services.queue.keyType", equalTo("Service"))
            .body("properties.encryption.services.blob.enabled", equalTo(true))
            .body("properties.primaryEndpoints.blob", equalTo("http://patchacct.blob.core.windows.net/"));

        given().when().get(account).then().statusCode(200)
            .body("kind", equalTo("StorageV2"))
            .body("sku.name", equalTo("Premium_LRS"))
            .body("properties.minimumTlsVersion", equalTo("TLS1_2"));

        given().contentType("application/json").body("{\"tags\":{\"team\":\"data\"}}")
            .when().patch(account).then().statusCode(200)
            .body("tags.team", equalTo("data"))
            .body("properties.minimumTlsVersion", equalTo("TLS1_2"))
            .body("sku.name", equalTo("Premium_LRS"));
    }
}
