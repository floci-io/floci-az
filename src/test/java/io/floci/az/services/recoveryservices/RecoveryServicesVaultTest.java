package io.floci.az.services.recoveryservices;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The {@code Microsoft.RecoveryServices/vaults} management plane. The expected bodies, codes and messages are the ones
 * Azure was recorded to answer for the same requests (api-version 2025-08-01), unless a test says otherwise.
 */
@QuarkusTest
@DisplayName("Microsoft.RecoveryServices: vaults")
class RecoveryServicesVaultTest {

    private static final String SUB = "/subscriptions/b3000000-0000-4000-8000-000000000001";
    private static final String GROUP = SUB + "/resourceGroups/rg/providers/Microsoft.RecoveryServices/vaults";
    private static final String API = "?api-version=2025-08-01";
    private static final String PUBLIC = "\"publicNetworkAccess\": \"Enabled\"";
    private static final String SKU = "\"sku\": {\"name\": \"Standard\"}";
    private static final String MINIMAL = body(PUBLIC, "");
    private static final String MONITORING = "\"monitoringSettings\": {\"azureMonitorAlertSettings\": "
            + "{\"alertsForAllJobFailures\": \"Disabled\", \"alertsForAllReplicationIssues\": \"Enabled\", "
            + "\"alertsForAllFailoverIssues\": \"Enabled\"}, \"classicAlertSettings\": "
            + "{\"alertsForCriticalOperations\": \"Disabled\", \"emailNotificationsForSiteRecovery\": \"Disabled\"}}";
    private static final String LOCKED = "Storage Redundancy option is locked when the first machine is registered "
            + "with the vault, and cannot be modified thereafter. ";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String body(String properties, String extra) {
        return "{\"location\": \"eastus2\", " + SKU + ", \"properties\": {" + properties + "}" + extra + "}";
    }

    private static String redundancy(String storage, String crossRegion) {
        return "\"redundancySettings\": {\"standardTierStorageRedundancy\": \"" + storage
                + "\", \"crossRegionRestore\": \"" + crossRegion + "\"}";
    }

    private static String immutability(String state) {
        return "\"securitySettings\": {\"immutabilitySettings\": {\"state\": \"" + state + "\"}}";
    }

    private static RequestSpecification json(String body) {
        return given().contentType("application/json").body(body);
    }

    private static Response put(String name, String body) {
        return json(body).when().put(GROUP + "/" + name + API);
    }

    private static Response patch(String name, String body) {
        return json(body).when().patch(GROUP + "/" + name + API);
    }

    private static Response patchProperties(String name, String properties) {
        return patch(name, "{\"properties\": {" + properties + "}}");
    }

    private static Response get(String path) {
        return given().when().get(GROUP + "/" + path);
    }

    private static Response vault(String name) {
        return get(name + API);
    }

    private static void refusesParameter(Response response, String parameter) {
        response.then().statusCode(400)
                .body("error.code", equalTo("InvalidRestApiParameter"))
                .body("error.message", equalTo(parameter + " parameter is invalid. Please provide a valid "
                        + parameter))
                .body("error", hasKey("target"))
                .body("error.details", nullValue());
    }

    @Test
    void aNewVaultHasAzuresDefaults() {
        Response created = put("vault1", MINIMAL);
        created.then().statusCode(201)
                .header("Azure-AsyncOperation", containsString("/vaults/vault1/operationStatus/"))
                .header("Location", nullValue())
                .body("id", equalTo(GROUP + "/vault1"))
                .body("name", equalTo("vault1"))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults"))
                .body("location", equalTo("eastus2"))
                .body("sku", equalTo(Map.of("name", "Standard")))
                .body("etag", matchesPattern("W/\"datetime'\\d{4}-\\d\\d-\\d\\dT\\d\\d%3A\\d\\d%3A\\d\\d\\.\\d{7}Z'\""))
                .body("$", not(hasKey("tags")))
                .body("$", not(hasKey("identity")));
        Map<String, Object> properties = created.path("properties");
        assertEquals(Map.ofEntries(
                Map.entry("provisioningState", "Succeeded"),
                Map.entry("privateEndpointStateForBackup", "None"),
                Map.entry("privateEndpointStateForSiteRecovery", "None"),
                Map.entry("backupStorageVersion", "Unassigned"),
                Map.entry("securitySettings", Map.of(
                        "softDeleteSettings", Map.of("softDeleteRetentionPeriodInDays", 14,
                                "softDeleteState", "AlwaysON", "enhancedSecurityState", "AlwaysON"),
                        "multiUserAuthorization", "Disabled",
                        "sourceScanConfiguration", Map.of("state", "Disabled"))),
                Map.entry("redundancySettings", Map.of("standardTierStorageRedundancy", "GeoRedundant",
                        "crossRegionRestore", "Disabled")),
                Map.entry("secureScore", "Adequate"),
                Map.entry("bcdrSecurityLevel", "Good"),
                Map.entry("publicNetworkAccess", "Enabled"),
                Map.entry("restoreSettings", Map.of("crossSubscriptionRestoreSettings",
                        Map.of("crossSubscriptionRestoreState", "Enabled")))), properties);
        assertEquals(created.path("$").toString(), vault("vault1").path("$").toString());
    }

    @Test
    void anOlderApiVersionHasNoSourceScan() {
        put("vault1", MINIMAL);
        get("vault1?api-version=2024-04-01").then().statusCode(200)
                .body("properties.securitySettings", not(hasKey("sourceScanConfiguration")))
                .body("properties.securitySettings", hasKey("softDeleteSettings"));
        get("vault1?api-version=2025-02-01").then()
                .body("properties.securitySettings", hasKey("sourceScanConfiguration"));
    }

    @Test
    void theOperationOfACreateHasSucceeded() {
        String operation = put("vault1", MINIMAL).header("Azure-AsyncOperation");
        String path = operation.substring(operation.indexOf("/subscriptions"));
        String id = path.substring(0, path.indexOf('?'));
        given().urlEncodingEnabled(false).when().get(path).then().statusCode(200)
                .body("id", equalTo(id))
                .body("name", equalTo(id.substring(id.lastIndexOf('/') + 1)))
                .body("status", equalTo("Succeeded"))
                .body("$", not(hasKey("error")));
    }

    @Test
    void anUnknownOperationIsAnInternalError() {
        put("vault1", MINIMAL);
        String unknownOutcome = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("Running;1;00000000".getBytes(StandardCharsets.UTF_8));
        for (String operation : List.of("NDA5NTswMDAwMDAwMA", "not-base64-!", unknownOutcome)) {
            get("vault1/operationStatus/" + operation + API).then().statusCode(500)
                    .body("error.code", equalTo("CloudInternalError"));
            get("vault1/operationResults/" + operation + API).then().statusCode(500);
        }
    }

    @Test
    void aMissingVaultIsAnsweredByArm() {
        String message = "The Resource 'Microsoft.RecoveryServices/vaults/none' under resource group 'rg' was not "
                + "found. For more details please go to https://aka.ms/ARMResourceNotFoundFix";
        for (Response response : List.of(vault("none"), patch("none", "{}"), get("none/backupPolicies" + API),
                get("none/backupPolicies/p" + API), get("none/backupconfig/vaultconfig" + API))) {
            response.then().statusCode(404)
                    .body("error.code", equalTo("ResourceNotFound"))
                    .body("error.message", equalTo(message));
        }
        given().when().delete(GROUP + "/none" + API).then().statusCode(204);
    }

    @Test
    void aPutKeepsTheTagsAndSettingsItLeavesOut() {
        put("vault1", body(PUBLIC + ", " + MONITORING + ", " + immutability("Unlocked") + ", "
                + redundancy("LocallyRedundant", "Disabled"), ", \"tags\": {\"a\": \"1\"}")).then().statusCode(201);
        Map<String, Object> before = vault("vault1").path("properties");

        put("vault1", MINIMAL).then().statusCode(200)
                .header("Azure-AsyncOperation", nullValue())
                .body("tags", equalTo(Map.of("a", "1")))
                .body("properties", equalTo(before))
                .body("properties.redundancySettings.standardTierStorageRedundancy", equalTo("LocallyRedundant"))
                .body("properties.securitySettings.immutabilitySettings.state", equalTo("Unlocked"))
                .body("properties.monitoringSettings.classicAlertSettings.alertsForCriticalOperations",
                        equalTo("Disabled"));
    }

    @Test
    void aPutChangesTheSku() {
        put("vault1", MINIMAL);
        String premium = MINIMAL.replace(SKU, "\"sku\": {\"name\": \"RS0\", \"tier\": \"Standard\"}");
        put("vault1", premium).then().statusCode(200).body("sku", equalTo(Map.of("name", "RS0", "tier", "Standard")));
        put("vault1", MINIMAL).then().statusCode(200).body("sku", equalTo(Map.of("name", "Standard")));
    }

    @Test
    void aPatchCannotChangeTheSku() {
        put("vault1", MINIMAL);
        String answer = patch("vault1", "{\"sku\": {\"name\": \"RS0\", \"tier\": \"Standard\"}}")
                .then().statusCode(400).extract().asString();
        assertEquals("PATCH is not allowed for the following attributesPassed sku: {\"name\":\"RS0\",\"tier\":"
                + "\"Standard\",\"size\":null,\"family\":null,\"capacity\":null}, Existing sku: {\"name\":"
                + "\"Standard\",\"tier\":null,\"size\":null,\"family\":null,\"capacity\":null}\n", answer);
        patch("vault1", "{" + SKU + "}").then().statusCode(200);
    }

    @Test
    void aPutWithoutALocationIsRefusedByArm() {
        put("vault1", "{" + SKU + ", \"properties\": {" + PUBLIC + "}}").then().statusCode(400)
                .body("error.code", equalTo("LocationRequired"));
        put("vault1", MINIMAL);
        put("vault1", MINIMAL.replace("eastus2", "westus2")).then().statusCode(409)
                .body("error.code", equalTo("InvalidResourceLocation"));
        put("vault1", MINIMAL.replace("eastus2", "East US 2")).then().statusCode(200)
                .body("location", equalTo("eastus2"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "properties          | {'location': 'eastus2', 'properties': {'publicNetworkAccess': 'Enabled'}}",
        "sku                 | {'location': 'eastus2', 'sku': {'name': 'Gold'}, 'properties': {'publicNetworkAccess': 'Enabled'}}",
        "sku                 | {'location': 'eastus2', 'sku': {'name': 'RS0'}, 'properties': {'publicNetworkAccess': 'Enabled'}}",
        "PublicNetworkAccess | {'location': 'eastus2', 'sku': {'name': 'Standard'}, 'properties': {}}",
        "NetworkSettings     | {'location': 'eastus2', 'sku': {'name': 'Standard'}, 'properties': {'publicNetworkAccess': 'Nope'}}"
    })
    void aPutNamesTheParameterItRefuses(String parameter, String sent) {
        refusesParameter(put("vault1", sent.replace('\'', '"').replace("\"\"", "\"")), parameter);
        vault("vault1").then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "1vault", "a_vault", "vault-", "a2345678901234567890123456789012345678901234567890x"})
    void aBadNameIsRefused(String name) {
        refusesParameter(put(name, MINIMAL), "resourceName");
    }

    @ParameterizedTest
    @ValueSource(strings = {"f1", "a2345678901234567890123456789012345678901234567890"})
    void theShortestAndLongestNamesAreTaken(String name) {
        put(name, MINIMAL).then().statusCode(201);
    }

    @Test
    void redundancyIsCheckedAndChanged() {
        refusesParameter(put("vault1", body(PUBLIC + ", " + redundancy("Nope", "Disabled"), "")),
                "RedundancySettings");
        refusesParameter(put("vault1", body(PUBLIC + ", " + redundancy("LocallyRedundant", "Enabled"), "")),
                "CrossRegionRestore");
        put("vault1", MINIMAL);
        patchProperties("vault1", redundancy("ZoneRedundant", "Disabled")).then().statusCode(202);
        vault("vault1").then()
                .body("properties.redundancySettings.standardTierStorageRedundancy", equalTo("ZoneRedundant"));
        get("vault1/backupstorageconfig/vaultstorageconfig?api-version=2023-02-01").then().statusCode(200)
                .body("name", equalTo("vaultstorageconfig"))
                .body("properties", equalTo(Map.of("storageModelType", "ZoneRedundant", "storageType",
                        "ZoneRedundant", "dedupState", "Disabled", "xcoolState", "Disabled", "storageTypeState",
                        "Unlocked", "crossRegionRestoreFlag", false)));
    }

    @Test
    void crossRegionRestoreCannotBeTurnedOffAgain() {
        put("vault1", body(PUBLIC + ", " + redundancy("GeoRedundant", "Enabled"), "")).then().statusCode(201)
                .body("properties.redundancySettings.crossRegionRestore", equalTo("Enabled"));

        Response accepted = patchProperties("vault1", redundancy("GeoRedundant", "Disabled"));
        accepted.then().statusCode(202).body(emptyString());
        poll(accepted.header("Azure-AsyncOperation")).then().statusCode(200)
                .body("status", equalTo("Failed"))
                .body("startTime", matchesPattern("\\d{1,2}/\\d{1,2}/\\d{4} \\d{1,2}:\\d\\d:\\d\\d [AP]M"))
                .body("endTime", notNullValue())
                .body("error.code", equalTo("StorageModelModifyError"))
                .body("error.message", equalTo(LOCKED));
        poll(accepted.header("Location")).then().statusCode(400)
                .body("error.code", equalTo("StorageModelModifyError"));
        vault("vault1").then().body("properties.redundancySettings.crossRegionRestore", equalTo("Enabled"));

        Response put = put("vault1", body(PUBLIC + ", " + redundancy("GeoRedundant", "Disabled"), ""));
        put.then().statusCode(201).header("Location", nullValue())
                .body("properties.redundancySettings.crossRegionRestore", equalTo("Enabled"));
        poll(put.header("Azure-AsyncOperation")).then().body("status", equalTo("Failed"));
        vault("vault1").then().body("properties.redundancySettings.crossRegionRestore", equalTo("Enabled"));
    }

    @Test
    void aPutThatChangesSettingsStartsAnOperation() {
        put("vault1", MINIMAL);
        put("vault1", MINIMAL).then().statusCode(200).header("Azure-AsyncOperation", nullValue());
        put("vault1", body(PUBLIC + ", \"securitySettings\": {\"multiUserAuthorization\": \"Enabled\"}", ""))
                .then().statusCode(200).header("Azure-AsyncOperation", nullValue())
                .body("properties.securitySettings.multiUserAuthorization", equalTo("Disabled"));
        Response changed = put("vault1", body(PUBLIC + ", " + redundancy("ZoneRedundant", "Disabled"), ""));
        changed.then().statusCode(201).header("Location", nullValue())
                .body("properties.redundancySettings.standardTierStorageRedundancy", equalTo("ZoneRedundant"));
        poll(changed.header("Azure-AsyncOperation")).then().body("status", equalTo("Succeeded"));
    }

    /** Azure refused them at 2025-08-01. The Azure CLI sends them at 2026-07-01. */
    @Test
    void costManagementSettingsNeedANewerApiVersion() {
        String properties = PUBLIC + ", \"costManagementSettings\": {\"granularityLevel\": \"VaultLevel\"}";
        refusesParameter(put("vault1", body(properties, "")), "costManagementSettings");
        json(body(properties, "")).when().put(GROUP + "/vault1?api-version=2026-07-01").then().statusCode(201);
        refusesParameter(patchProperties("vault1", "\"costManagementSettings\": {}"), "costManagementSettings");
    }

    private static Response poll(String url) {
        return given().urlEncodingEnabled(false).when().get(url.substring(url.indexOf("/subscriptions")));
    }

    @Test
    void aPatchOfTagsAnswersTheVaultAndReplacesThem() {
        put("vault1", body(PUBLIC, ", \"tags\": {\"a\": \"1\"}"));
        String etag = vault("vault1").path("etag");
        patch("vault1", "{\"tags\": {\"b\": \"2\"}}").then().statusCode(200)
                .header("Azure-AsyncOperation", nullValue())
                .body("tags", equalTo(Map.of("b", "2")));
        assertNotEquals(etag, vault("vault1").path("etag"));
        patch("vault1", "{}").then().statusCode(200).body("tags", equalTo(Map.of("b", "2")));
    }

    @Test
    void aPatchOfSettingsIsAcceptedAndPolled() {
        put("vault1", body(PUBLIC, ", \"tags\": {\"a\": \"1\"}"));
        Response accepted = patch("vault1",
                "{\"tags\": {\"c\": \"3\"}, \"properties\": {\"publicNetworkAccess\": \"Disabled\"}}");
        accepted.then().statusCode(202).body(emptyString())
                .header("Retry-After", notNullValue())
                .header("Location", containsString("/vaults/vault1/operationResults/"));
        poll(accepted.header("Azure-AsyncOperation")).then().statusCode(200).body("status", equalTo("Succeeded"));
        Response result = poll(accepted.header("Location"));
        result.then().statusCode(200).body("name", equalTo("vault1"));
        assertEquals(Map.of("provisioningState", "Succeeded", "privateEndpointStateForBackup", "None",
                "privateEndpointStateForSiteRecovery", "None", "redundancySettings",
                Map.of("standardTierStorageRedundancy", "GeoRedundant", "crossRegionRestore", "Disabled")),
                result.path("properties"));
        vault("vault1").then()
                .body("tags", equalTo(Map.of("c", "3")))
                .body("properties.publicNetworkAccess", equalTo("Disabled"));
    }

    @Test
    void theOtherSettingsAreChangedByAPatch() {
        put("vault1", MINIMAL);
        patchProperties("vault1", MONITORING).then().statusCode(202);
        patchProperties("vault1", "\"restoreSettings\": {\"crossSubscriptionRestoreSettings\": "
                + "{\"crossSubscriptionRestoreState\": \"Disabled\"}}").then().statusCode(202);
        vault("vault1").then()
                .body("properties.monitoringSettings.azureMonitorAlertSettings.alertsForAllJobFailures",
                        equalTo("Disabled"))
                .body("properties.restoreSettings.crossSubscriptionRestoreSettings.crossSubscriptionRestoreState",
                        equalTo("Disabled"))
                .body("properties.publicNetworkAccess", equalTo("Enabled"));
        refusesParameter(patchProperties("vault1", "\"monitoringSettings\": {\"classicAlertSettings\": "
                + "{\"alertsForCriticalOperations\": \"Enabled\"}}"), "monitoringSettings");
        // Not recorded.
        refusesParameter(patchProperties("vault1", "\"restoreSettings\": {\"crossSubscriptionRestoreSettings\": "
                + "{\"crossSubscriptionRestoreState\": \"Nope\"}}"), "restoreSettings");
    }

    @Test
    void immutabilityIsTurnedOnAndOff() {
        put("vault1", MINIMAL);
        refusesParameter(patchProperties("vault1", immutability("Nope")), "ImmutabilitySettings.State");
        patchProperties("vault1", immutability("Unlocked")).then().statusCode(202);
        // A setting it already has is no change, so nothing is left to poll.
        patchProperties("vault1", immutability("Unlocked")).then().statusCode(200)
                .header("Azure-AsyncOperation", nullValue())
                .body("properties.securitySettings.immutabilitySettings.state", equalTo("Unlocked"));
        patchProperties("vault1", immutability("Disabled")).then().statusCode(202);
        vault("vault1").then()
                .body("properties.securitySettings.immutabilitySettings.state", equalTo("Disabled"))
                .body("properties.securitySettings.softDeleteSettings.softDeleteRetentionPeriodInDays", equalTo(14));
    }

    /** Inferred from the documentation: locking cannot be undone, so it was not tried in Azure. */
    @Test
    void aLockIsForGood() {
        put("vault1", MINIMAL);
        refusesParameter(patchProperties("vault1", immutability("Locked")), "ImmutabilitySettings.State");
        patchProperties("vault1", immutability("Unlocked"));
        patchProperties("vault1", immutability("Locked")).then().statusCode(202);
        patchProperties("vault1", immutability("Locked")).then().statusCode(200);
        for (String state : List.of("Unlocked", "Disabled")) {
            refusesParameter(patchProperties("vault1", immutability(state)), "ImmutabilitySettings.State");
        }
        vault("vault1").then().body("properties.securitySettings.immutabilitySettings.state", equalTo("Locked"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SoftDeleteRetentionPeriodInDays | \"softDeleteState\": \"Disabled\"",
        "SoftDeleteRetentionPeriodInDays | \"enhancedSecurityState\": \"Disabled\"",
        "SoftDeleteRetentionPeriodInDays | \"softDeleteRetentionPeriodInDays\": 5",
        "SoftDeleteRetentionPeriodInDays | \"softDeleteRetentionPeriodInDays\": 200",
        "SoftDeleteRetentionPeriodInDays | \"softDeleteRetentionPeriodInDays\": 14.5",
        "SoftDeleteRetentionPeriodInDays | \"softDeleteRetentionPeriodInDays\": 4294967310",
        "SoftDeleteState                 | \"softDeleteRetentionPeriodInDays\": 30",
        "SoftDeleteState                 | \"softDeleteState\": \"Enabled\", \"softDeleteRetentionPeriodInDays\": 14",
        "EnhancedSecurityState           | \"softDeleteState\": \"AlwaysON\", \"softDeleteRetentionPeriodInDays\": 30",
        "securitySettings                | \"softDeleteState\": \"Nope\""
    }, quoteCharacter = '~')
    void softDeleteCannotBeWeakened(String parameter, String settings) {
        put("vault1", MINIMAL);
        String properties = "\"securitySettings\": {\"softDeleteSettings\": {" + settings + "}}";
        refusesParameter(patchProperties("vault1", properties), parameter);
        refusesParameter(put("vault2", body(PUBLIC + ", " + properties, "")), parameter);
    }

    /** What {@code az backup vault create} sends. Azure's own answers spell the state {@code AlwaysON}. */
    @Test
    void softDeleteAsTheAzureCliSendsIt() {
        json("{\"location\": \"eastus\", \"sku\": {\"name\": \"Standard\"}, \"properties\": {\"publicNetworkAccess\":"
                + " \"Enabled\", \"securitySettings\": {\"softDeleteSettings\": {\"enhancedSecurityState\": \"AlwaysOn\","
                + " \"softDeleteState\": \"AlwaysOn\", \"softDeleteRetentionPeriodInDays\": 14}}}}")
                .when().put(GROUP + "/fromcli" + API).then().statusCode(201)
                .body("properties.securitySettings.softDeleteSettings", equalTo(Map.of("softDeleteRetentionPeriodInDays",
                        14, "softDeleteState", "AlwaysON", "enhancedSecurityState", "AlwaysON")));
    }

    /** Inferred: Azure was not seen to accept a change of soft delete, but asked for each state in its refusals. */
    @Test
    void softDeleteCanBeLengthened() {
        put("vault1", MINIMAL);
        patchProperties("vault1", "\"securitySettings\": {\"softDeleteSettings\": {\"softDeleteState\": \"AlwaysON\","
                + " \"enhancedSecurityState\": \"AlwaysON\", \"softDeleteRetentionPeriodInDays\": 30}}").then().statusCode(202);
        get("vault1/backupconfig/vaultconfig?api-version=2023-02-01").then().statusCode(200)
                .body("properties.softDeleteRetentionPeriodInDays", equalTo(30));
    }

    @Test
    void theBackupConfigIsReadOnlyHere() {
        put("vault1", MINIMAL);
        String path = "vault1/backupconfig/vaultconfig?api-version=2023-02-01";
        get(path).then().statusCode(200)
                .body("id", equalTo(GROUP + "/vault1/backupconfig/vaultconfig"))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults/backupconfig"))
                .body("properties", equalTo(Map.of("enhancedSecurityState", "AlwaysON", "softDeleteFeatureState",
                        "AlwaysON", "softDeleteRetentionPeriodInDays", 14, "isSoftDeleteFeatureStateEditable", true)));
        json("{\"properties\": {\"softDeleteFeatureState\": \"Disabled\"}}").when().patch(GROUP + "/" + path)
                .then().statusCode(400).body("error.code", equalTo("BMSUserErrorSoftDeleteUseVaultApi"));
    }

    @Test
    void identitiesFollowTheWrite() {
        String system = ", \"identity\": {\"type\": \"SystemAssigned\"}";
        String none = ", \"identity\": {\"type\": \"None\"}";
        put("vault1", body(PUBLIC, none)).then().statusCode(201)
                .body("identity", equalTo(Map.of("type", "None")));
        put("vault1", MINIMAL).then().statusCode(200).body("identity", equalTo(Map.of("type", "None")));

        Response patched = patch("vault1", "{\"identity\": {\"type\": \"SystemAssigned\"}}");
        patched.then().statusCode(200).body("identity.type", equalTo("SystemAssigned"));
        String principal = patched.path("identity.principalId");
        assertNotNull(principal);

        put("vault1", MINIMAL).then().statusCode(400)
                .body("error.code", equalTo("ManagedIdentityDetailsNotPresent"))
                .body("error.message", equalTo("Managed Identity details once set needs to present in subsequent PUT "
                        + "Request for the vault"));
        put("vault1", body(PUBLIC, system)).then().statusCode(200).body("identity.principalId", equalTo(principal));
        put("vault1", body(PUBLIC, none)).then().statusCode(200).body("identity", equalTo(Map.of("type", "None")));
        patch("vault1", "{\"identity\": {\"type\": \"Nope\"}}").then().statusCode(400)
                .body("error.code", equalTo("InvalidRequestContent"));
    }

    @Test
    void aUserAssignedIdentityIsAcceptedAndPolled() {
        String identity = SUB + "/resourceGroups/rg/providers/Microsoft.ManagedIdentity/userAssignedIdentities/id1";
        String patch = "{\"identity\": {\"type\": \"UserAssigned\", \"userAssignedIdentities\": {\"" + identity
                + "\": {}}}}";
        put("vault1", MINIMAL);
        patch("vault1", patch).then().statusCode(400).body("error.code", equalTo("FailedIdentityOperation"));
        String client = json("{\"location\": \"eastus2\"}").when().put(identity + "?api-version=2023-01-31")
                .path("properties.clientId");
        patch("vault1", patch).then().statusCode(202).body(emptyString());
        Map<String, Map<String, String>> assigned = vault("vault1").path("identity.userAssignedIdentities");
        assertEquals(client, assigned.get(identity).get("clientId"));
        assertNotNull(vault("vault1").path("identity.tenantId"));
        // Inferred: the identity it has is no change.
        patch("vault1", patch).then().statusCode(200).body("identity.type", equalTo("UserAssigned"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1]", "{\"location\": \"eastus2\", \"tags\": \"x\"}", "{\"location\": \"eastus2\", "
            + "\"properties\": 1}", "{\"location\": \"eastus2\", \"sku\": \"Standard\"}"})
    void aBodyOfTheWrongShapeIsRefusedByArm(String body) {
        put("vault1", body).then().statusCode(400).body("error.code", equalTo("InvalidRequestContent"));
    }

    /** Azure answers 500 to settings it cannot read, and names the security settings. Each was recorded. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "\"encryption\": \"bad\" |",
        "\"encryption\": [1] |",
        "\"encryption\": 1 |",
        "\"encryption\": {\"keyVaultProperties\": \"bad\"} |",
        "\"encryption\": {\"keyVaultProperties\": {\"keyUri\": {\"a\": 1}}} |",
        "\"encryption\": {\"kekIdentity\": [1]} |",
        "\"encryption\": {\"kekIdentity\": {\"useSystemAssignedIdentity\": \"bad\"}} |",
        "\"encryption\": {\"infrastructureEncryption\": {\"a\": 1}} |",
        "\"redundancySettings\": \"bad\" |",
        "\"restoreSettings\": \"bad\" |",
        "\"restoreSettings\": {\"crossSubscriptionRestoreSettings\": \"bad\"} |",
        "\"monitoringSettings\": \"bad\" |",
        "\"encryption\": {} | keyVaultUri",
        "\"encryption\": {\"infrastructureEncryption\": \"bad\"} | infrastructionEncryption",
        "\"securitySettings\": \"bad\" | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": [1]} | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": \"bad\"} | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": {\"state\": \"bad\"}} | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": {\"state\": {\"a\": 1}}} | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": {\"state\": \"Disabled\", "
                + "\"sourceScanIdentity\": \"bad\"}} | securitySettings",
        "\"securitySettings\": {\"softDeleteSettings\": \"bad\"} | securitySettings",
        "\"securitySettings\": {\"immutabilitySettings\": \"bad\"} | securitySettings",
        "\"securitySettings\": {\"immutabilitySettings\": [1]} | securitySettings",
        "\"securitySettings\": {\"multiUserAuthorization\": {\"a\": 1}} | securitySettings",
        // Not recorded: the other members with the same kind of mistake.
        "\"encryption\": {\"kekIdentity\": {\"userAssignedIdentity\": 1}} |",
        "\"securitySettings\": {\"sourceScanConfiguration\": {\"sourceScanIdentity\": "
                + "{\"operationIdentityType\": 1}}} | securitySettings",
        "\"securitySettings\": {\"sourceScanConfiguration\": {\"sourceScanIdentity\": "
                + "{\"userAssignedIdentity\": 1}}} | securitySettings"
    })
    void settingsOfTheWrongShapeChangeNothing(String settings, String parameter) {
        put("vault1", MINIMAL);
        Map<String, Object> before = vault("vault1").path("$");
        for (Response refused : List.of(patchProperties("vault1", settings),
                put("vault1", body(PUBLIC + ", " + settings, "")))) {
            if (parameter == null) {
                refused.then().statusCode(500).body("error.code", equalTo("CloudInternalError"));
            } else {
                refusesParameter(refused, parameter);
            }
            // The whole vault: its properties and its etag.
            assertEquals(before, vault("vault1").path("$"));
        }
        // A new vault is refused too, which is not recorded, and is not there afterwards.
        put("vault2", body(PUBLIC + ", " + settings, "")).then().statusCode(parameter == null ? 500 : 400);
        vault("vault2").then().statusCode(404);
    }

    @Test
    void settingsOfTheRightShapeAreStored() {
        put("vault1", MINIMAL);
        Map<String, Object> security = vault("vault1").path("properties.securitySettings");
        // Recorded: an empty source scan keeps its state, and a setting Azure does not know is dropped.
        for (String accepted : List.of("\"sourceScanConfiguration\": {}",
                "\"sourceScanConfiguration\": {\"state\": \"Disabled\"}", "\"nope\": 1")) {
            patchProperties("vault1", "\"securitySettings\": {" + accepted + "}").then().statusCode(200);
            assertEquals(security, vault("vault1").path("properties.securitySettings"));
        }
        // Not recorded: it needs a key. The body is the one the API describes.
        String key = "https://kv.vault.azure.net/keys/key1";
        patchProperties("vault1", "\"encryption\": {\"keyVaultProperties\": {\"keyUri\": \"" + key + "\"}, "
                + "\"kekIdentity\": {\"useSystemAssignedIdentity\": true}, \"infrastructureEncryption\": "
                + "\"Disabled\"}").then().statusCode(202);
        vault("vault1").then().body("properties.encryption.keyVaultProperties.keyUri", equalTo(key))
                .body("properties.encryption.kekIdentity.useSystemAssignedIdentity", equalTo(true));
    }

    @Test
    void aDeleteTakesThePoliciesWithIt() {
        put("vault1", MINIMAL);
        given().when().delete(GROUP + "/vault1/backupPolicies/EnhancedPolicy" + API).then().statusCode(200);
        Response deleted = given().when().delete(GROUP + "/VAULT1" + API);
        deleted.then().statusCode(202).body(emptyString());

        vault("vault1").then().statusCode(404);
        poll(deleted.header("Azure-AsyncOperation")).then().statusCode(200).body("status", equalTo("Succeeded"));
        poll(deleted.header("Location")).then().statusCode(204);
        given().when().delete(GROUP + "/vault1" + API).then().statusCode(204);

        put("vault1", MINIMAL).then().statusCode(201);
        get("vault1/backupPolicies" + API).then().body("value", hasSize(3));
    }

    @Test
    void theVmwareSettingIsNullUntilWritten() {
        put("vault1", MINIMAL);
        String api = "?api-version=2024-04-01";
        Map<String, Object> unset = get("vault1/replicationVaultSettings/default" + api).path("$");
        assertEquals(Set.of("id", "name", "type", "properties"), unset.keySet());
        assertNull(unset.get("properties"));
        get("vault1/replicationVaultSettings" + api).then().body("value", empty()).body("$", hasKey("nextLink"));

        json("{\"properties\": {\"vmwareToAzureProviderType\": \"Vmware\"}}").when()
                .put(GROUP + "/vault1/replicationVaultSettings/default" + api).then().statusCode(200);
        put("vault1", MINIMAL);
        get("vault1/replicationVaultSettings/default" + api).then().statusCode(200)
                .body("name", equalTo("default"))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults/replicationVaultSettings"))
                .body("properties.vmwareToAzureProviderType", equalTo("Vmware"))
                .body("properties", hasKey("migrationSolutionId"));
        get("vault1/replicationVaultSettings" + api).then().body("value", hasSize(1));
        json("{}").when().put(GROUP + "/vault1/replicationVaultSettings/default" + api).then().statusCode(400);
    }

    @Test
    void listsAndUnknownPathsAreAnswered() {
        put("Vault1", MINIMAL);
        given().when().get(GROUP + API).then().statusCode(200).body("value", hasSize(1))
                .body("value[0].name", equalTo("Vault1"))
                .body("value[0].properties.keySet()", containsInAnyOrder("provisioningState",
                        "privateEndpointStateForBackup", "privateEndpointStateForSiteRecovery", "secureScore",
                        "bcdrSecurityLevel", "publicNetworkAccess", "restoreSettings"));
        given().when().get(SUB + "/resourceGroups/other/providers/Microsoft.RecoveryServices/vaults" + API)
                .then().statusCode(200).body("value", empty());
        vault("vault1").then().statusCode(200).body("name", equalTo("Vault1"));
        get("vault1/backupProtectedItems?api-version=2023-02-01").then().statusCode(200).body("value", empty());
        get("vault1/backupEngines" + API).then().statusCode(404)
                .body("error.message", startsWith("Unknown Microsoft.RecoveryServices path"));
        given().when().post(GROUP + "/vault1" + API).then().statusCode(405);
    }
}
