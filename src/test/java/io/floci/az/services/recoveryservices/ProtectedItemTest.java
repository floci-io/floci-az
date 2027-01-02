package io.floci.az.services.recoveryservices;

import io.floci.az.services.recoveryservices.RecoveryServicesModels.ProtectedItem;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The virtual machines a vault protects. The expected bodies, codes and messages are the ones Azure was recorded to
 * answer for the same requests (api-version 2023-02-01 for an item, 2024-10-01 for the lists), unless a test says
 * otherwise.
 */
@QuarkusTest
@DisplayName("Microsoft.RecoveryServices: protected virtual machines")
class ProtectedItemTest {

    private static final String GROUP = "/subscriptions/b3000000-0000-4000-8000-000000000004/resourceGroups/rg";
    private static final String VAULT = GROUP + "/providers/Microsoft.RecoveryServices/vaults/vault1";
    private static final String OTHER = GROUP + "/providers/Microsoft.RecoveryServices/vaults/vault2";
    private static final String VMS = GROUP + "/providers/Microsoft.Compute/virtualMachines/";
    private static final String VM = VMS + "vm1";
    private static final String CONTAINER = "/protectionContainers/iaasvmcontainer;iaasvmcontainerv2;rg;vm1";
    private static final String ITEM_PATH =
            "/backupFabrics/Azure" + CONTAINER + "/protectedItems/VM;iaasvmcontainerv2;rg;vm1";
    private static final String ITEM = VAULT + ITEM_PATH;
    private static final String ANSWERED_ID = VAULT + "/backupFabrics/Azure/protectionContainers/IaasVMContainer;"
            + "iaasvmcontainerv2;rg;vm1/protectedItems/VM;iaasvmcontainerv2;rg;vm1";
    private static final String API = "?api-version=2023-02-01";
    private static final String LISTS = "?api-version=2024-10-01";
    private static final String TYPE = "\"protectedItemType\": \"Microsoft.Compute/virtualMachines\"";
    private static final String SOURCE = "\"sourceResourceId\": \"" + VM + "\"";
    private static final String BY_DEFAULT = policy("DefaultPolicy") + ", " + SOURCE;
    private static final String BAD_REQUEST = "BMSUserErrorInvalidConfigureProtectionRequest";
    private static final String STATE = "properties.protectionState";
    private static final String VMS_ONLY = "backupManagementType eq 'AzureIaasVM'";
    private static final String TIME = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{7}Z";

    @BeforeEach
    void createVaultAndMachine() {
        given().post("/_floci/state/reset").then().statusCode(200);
        putVault(VAULT, "eastus2", "Disabled", 14);
        putMachine("vm1", "eastus2");
    }

    private static void putVault(String vault, String location, String immutability, int softDeleteDays) {
        given().contentType("application/json").body("{\"location\": \"" + location + "\", \"sku\": {\"name\": "
                + "\"Standard\"}, \"properties\": {\"publicNetworkAccess\": \"Enabled\", \"securitySettings\": "
                + "{\"immutabilitySettings\": {\"state\": \"" + immutability + "\"}, \"softDeleteSettings\": "
                + "{\"softDeleteState\": \"AlwaysON\", \"enhancedSecurityState\": \"AlwaysON\", "
                + "\"softDeleteRetentionPeriodInDays\": " + softDeleteDays + "}}}}")
                .when().put(vault + "?api-version=2025-08-01").then().statusCode(201);
    }

    private static void putMachine(String name, String location) {
        given().contentType("application/json").body("{\"location\": \"" + location + "\", \"properties\": "
                + "{\"hardwareProfile\": {\"vmSize\": \"Standard_D2s_v3\"}, \"storageProfile\": {\"dataDisks\": "
                + "[{\"lun\": 0, \"name\": \"data\", \"createOption\": \"Empty\", \"diskSizeGB\": 4}]}, "
                + "\"osProfile\": {\"computerName\": \"vm\", \"adminUsername\": \"u\"}}}")
                .when().put(VMS + name + "?api-version=2024-11-01").then().statusCode(201);
    }

    private static String policy(String name) {
        return "\"policyId\": \"" + VAULT + "/backupPolicies/" + name + "\"";
    }

    private static Response put(String path, String properties) {
        return given().contentType("application/json")
                .body("{\"properties\": {" + TYPE + (properties.isEmpty() ? "" : ", " + properties) + "}}")
                .when().put(path + API);
    }

    private static ValidatableResponse get(String path) {
        return given().when().get(path + API).then();
    }

    private static ValidatableResponse list(String collection, String filter) {
        return given().queryParam("api-version", "2024-10-01").queryParam("$filter", filter)
                .when().get(VAULT + "/" + collection).then();
    }

    private static void refuses(Response response, String code) {
        response.then().statusCode(400).body("error.code", equalTo(code));
    }

    /** The status of the operation a write answered with. */
    private static ValidatableResponse operation(Response accepted) {
        accepted.then().statusCode(202).header("Retry-After", "1")
                .header("Location", containsString("/operationResults/"));
        return given().when().get(accepted.getHeader("Azure-AsyncOperation")).then().statusCode(200);
    }

    private static void succeeds(Response accepted) {
        operation(accepted).body("status", equalTo("Succeeded"));
    }

    private static void fails(Response accepted, String code) {
        operation(accepted).body("status", equalTo("Failed")).body("error.code", equalTo(code));
    }

    private static void protect() {
        succeeds(put(ITEM, BY_DEFAULT));
    }

    private static Response delete(String path) {
        return given().when().delete(path + API);
    }

    @Test
    void aProtectedMachineIsAnsweredAsAzureAnswersIt() {
        get(ITEM).statusCode(404).body("error.code", equalTo("BMSUserErrorDataSourceObjectNotFound"));
        protect();
        get(ITEM).statusCode(200).body("id", equalTo(ANSWERED_ID))
                .body("name", equalTo("VM;iaasvmcontainerv2;rg;vm1"))
                .body("type", equalTo(
                        "Microsoft.RecoveryServices/vaults/backupFabrics/protectionContainers/protectedItems"))
                .body("properties.friendlyName", equalTo("vm1"))
                .body("properties.virtualMachineId", equalTo(VM)).body("properties.sourceResourceId", equalTo(VM))
                .body("properties.protectionStatus", equalTo("Healthy")).body(STATE, equalTo("IRPending"))
                .body("properties.healthStatus", equalTo("Passed"))
                .body("properties.lastBackupStatus", equalTo(""))
                .body("properties.lastBackupTime", equalTo("2001-01-01T00:00:00Z"))
                .body("properties.protectedItemDataId", matchesPattern("\\d{15}"))
                .body("properties.policyType", equalTo("V1"))
                .body("properties.protectedItemType", equalTo("Microsoft.Compute/virtualMachines"))
                .body("properties.backupManagementType", equalTo("AzureIaasVM"))
                .body("properties.workloadType", equalTo("VM"))
                .body("properties.containerName", equalTo("iaasvmcontainerv2;rg;vm1"))
                .body("properties.policyId", equalTo(VAULT + "/backupPolicies/DefaultPolicy"))
                .body("properties.policyName", equalTo("DefaultPolicy"))
                .body("properties.vaultId", equalTo("https://management.azure.com" + VAULT))
                .body("properties.isArchiveEnabled", equalTo(false))
                .body("properties.softDeleteRetentionPeriod", equalTo(0))
                .body("properties", not(hasKey("isScheduledForDeferredDelete")))
                .body("properties", not(hasKey("extendedProperties")));
    }

    @Test
    void theOperationNamesTheJob() {
        Response accepted = put(ITEM, BY_DEFAULT);
        String job = operation(accepted).body("startTime", matchesPattern(TIME))
                .body("endTime", matchesPattern(TIME))
                .body("properties.objectType", equalTo("OperationStatusJobExtendedInfo"))
                .extract().path("properties.jobId");
        String operation = accepted.getHeader("Azure-AsyncOperation").replaceAll(".*/operationsStatus/|[?].*", "");
        given().when().get(VAULT + "/backupOperations/" + operation + LISTS).then().statusCode(200)
                .body("id", equalTo(operation)).body("name", equalTo(operation));
        given().when().get(VAULT + "/backupJobs/" + job + LISTS).then().statusCode(200)
                .body("id", equalTo(VAULT + "/backupJobs/" + job)).body("name", equalTo(job))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults/backupJobs"))
                .body("properties.jobType", equalTo("AzureIaaSVMJob"))
                .body("properties.containerName", equalTo("iaasvmcontainerv2;rg;vm1"))
                .body("properties.virtualMachineVersion", equalTo("Compute"))
                .body("properties.entityFriendlyName", equalTo("vm1"))
                .body("properties.backupManagementType", equalTo("AzureIaasVM"))
                .body("properties.operation", equalTo("ConfigureBackup"))
                .body("properties.status", equalTo("Completed"))
                .body("properties.startTime", matchesPattern(TIME))
                .body("properties", not(hasKey("errorDetails")));
        given().when().get(VAULT + "/backupJobs/" + job + LISTS).then()
                .body("properties.extendedInfo.tasksList", empty())
                .body("properties.extendedInfo.propertyBag", equalTo(Map.of("VM Name", "vm1", "Policy Name",
                        "DefaultPolicy")));
        list("backupJobs", "").body("value[0].properties", not(hasKey("extendedInfo")));
        given().when().get(accepted.getHeader("Location")).then().statusCode(200).body("id", equalTo(ANSWERED_ID));
        String unknown = "/00000000-0000-4000-8000-000000000000";
        for (String path : new String[] {VAULT + "/backupOperations", ITEM + "/operationsStatus",
                ITEM + "/operationResults"}) {
            refuses(given().when().get(path + unknown + LISTS), "BMSUserErrorInvalidInput");
        }
        given().when().get(VAULT + "/backupJobs" + unknown + LISTS).then().statusCode(404)
                .body("error.code", equalTo("ResourceNotFound"))
                .body("error.message", containsString("VM no longer exists"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", SOURCE})
    void aRequestWithoutAPolicyIsNotInProperFormat(String properties) {
        refuses(put(ITEM, properties), BAD_REQUEST);
    }

    @Test
    void whatAzureRefusesAtOnce() {
        for (String body : new String[] {"{}", "{\"properties\": {" + BY_DEFAULT + "}}",
                "{\"properties\": {\"protectedItemType\": \"Nope\", " + BY_DEFAULT + "}}"}) {
            refuses(given().contentType("application/json").body(body).when().put(ITEM + API), BAD_REQUEST);
        }
        String inVault = VAULT + "/backupFabrics/Azure/protectionContainers/";
        refuses(put(ITEM, policy("DefaultPolicy")), "BMSUserErrorInvalidInput");
        refuses(put(ITEM, policy("nope") + ", " + SOURCE), "BMSUserErrorPolicyObjectNotFound");
        refuses(put(ITEM, policy("HourlyLogBackup") + ", " + SOURCE), "BMSUserErrorInvalidPolicyForGivenProvider");
        refuses(put(ITEM, "\"policyId\": \"DefaultPolicy\", " + SOURCE), "UserErrorInvalidRequestParameter");
        refuses(put(ITEM, policy("DefaultPolicy") + ", \"sourceResourceId\": \"nope\""), "LinkedInvalidPropertyId");
        refuses(put(ITEM.replace("vm1", "vm2"), BY_DEFAULT), "BMSUserErrorInvalidInput");
        refuses(put(inVault + "nope/protectedItems/nope", BY_DEFAULT), "BMSUserErrorProtectedItemNameIncorrectFormat");
        // Inferred: names that disagree with each other, or a source of another type.
        refuses(put(ITEM.replace("rg;vm1/", "rg;vm2/"), BY_DEFAULT), "BMSUserErrorProtectedItemNameIncorrectFormat");
        refuses(put(ITEM, policy("DefaultPolicy") + ", " + SOURCE.replace("virtualMachines", "disks")),
                "BMSUserErrorInvalidInput");
        get(ITEM).statusCode(404);
        list("backupJobs", "").statusCode(200).body("value", empty());
    }

    @Test
    void whatAzureRefusesInTheOperation() {
        fails(put(ITEM.replace("vm1", "vm2"), policy("DefaultPolicy") + ", " + SOURCE.replace("vm1", "vm2")),
                "AzureVMNotFound");
        fails(put(ITEM, BY_DEFAULT + disks("[7]", true)), "UserErrorInvalidDiskExSettings");
        putVault(OTHER, "westus2", "Disabled", 14);
        fails(put(OTHER + ITEM_PATH, BY_DEFAULT), "UserErrorRegionOfChoiceNotEnabledForCrossRegionProtection");
        get(ITEM).statusCode(404);
        list("backupJobs", "").statusCode(200).body("value", hasSize(2))
                .body("value[0].properties.status", equalTo("Failed"))
                .body("value[0].properties.errorDetails[0].errorCode", equalTo(400354))
                .body("value[0].properties.errorDetails[0].errorTitle", equalTo("UserErrorInvalidDiskExSettings"))
                .body("value[0].properties.errorDetails[0].recommendations", hasSize(1))
                .body("value[1].properties.entityFriendlyName", equalTo("vm2"));
        Response failed = put(ITEM, BY_DEFAULT + disks("[7]", false));
        given().when().get(failed.getHeader("Location")).then().statusCode(400)
                .body("error.code", equalTo("UserErrorInvalidDiskExSettings"))
                .body("error.message", endsWith("no list is provided. Please make sure there are disks attached to "
                        + "all the LUN numbers added to the list. For more information, refer "
                        + "https://aka.ms/ExcludeDiskFeature "));
        fails(put(ITEM, BY_DEFAULT + ", \"extendedProperties\": {\"diskExclusionProperties\": "
                + "{\"isInclusionList\": true}}"), "UserErrorInvalidDiskExSettings");
    }

    private static String disks(String luns, boolean included) {
        return ", \"extendedProperties\": {\"diskExclusionProperties\": {\"diskLunList\": " + luns
                + ", \"isInclusionList\": " + included + "}}";
    }

    @Test
    void theDisksToBackUpAreKeptAsSent() {
        succeeds(put(ITEM, BY_DEFAULT + disks("[0]", true)));
        get(ITEM).body("properties.extendedProperties.diskExclusionProperties.diskLunList", contains(0))
                .body("properties.extendedProperties.diskExclusionProperties.isInclusionList", equalTo(true));
        protect();
        get(ITEM).body("properties.extendedProperties.diskExclusionProperties.diskLunList", contains(0));
        for (boolean included : new boolean[] {true, false}) {
            succeeds(put(ITEM, BY_DEFAULT + disks("[]", included)));
            get(ITEM).body("properties.extendedProperties.diskExclusionProperties", equalTo(Map.of("diskLunList",
                    List.of(), "isInclusionList", included)));
        }
        succeeds(put(ITEM, "\"protectionState\": \"ProtectionStopped\", " + SOURCE));
        get(ITEM).body("properties.extendedProperties.diskExclusionProperties.isInclusionList", equalTo(false));
        succeeds(put(ITEM, BY_DEFAULT + ", \"extendedProperties\": {}"));
        get(ITEM).body("properties.extendedProperties", equalTo(Map.of()));
    }

    /** Terraform sends the semicolons as they are, the Azure CLI percent-encoded. */
    @Test
    void theSemicolonsOfAPathMayBeEncodedOrNot() {
        for (String path : new String[] {ITEM, ITEM.replace(";", "%3B")}) {
            succeeds(given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"properties\": {" + TYPE + ", " + BY_DEFAULT + "}}").when().put(path + API));
            given().urlEncodingEnabled(false).when().get(path + API).then().statusCode(200)
                    .body("id", equalTo(ANSWERED_ID));
        }
    }

    @Test
    void theNamesAndTheMachineHaveToBeTheSame() {
        for (String path : new String[] {ITEM.replace("containerv2;rg;vm1/", "containerv2;rg2;vm1/"),
                ITEM.replace("containerv2;rg;vm1/", "containerv2;rg;vm2/")}) {
            refuses(put(path, BY_DEFAULT), "BMSUserErrorProtectedItemNameIncorrectFormat");
        }
        for (String source : new String[] {SOURCE.replace("resourceGroups/rg/", "resourceGroups/rg2/"),
                SOURCE.replace("vm1", "vm2")}) {
            refuses(put(ITEM, policy("DefaultPolicy") + ", " + source), "BMSUserErrorInvalidInput");
        }
    }

    /** The filters of the Azure CLI. What Azure answers for an unknown type is recorded, a match is not. */
    @Test
    void theItemsAreFiltered() {
        protect();
        for (String one : new String[] {"", VMS_ONLY, "policyName eq 'defaultpolicy'", "friendlyName eq 'VM1'"}) {
            list("backupProtectedItems", one).statusCode(200).body("value", hasSize(1));
        }
        for (String none : new String[] {"policyName eq 'EnhancedPolicy'", "friendlyName eq 'vm2'",
                "backupManagementType eq 'AzureWorkload'"}) {
            list("backupProtectedItems", none).statusCode(200).body("value", empty());
        }
        list("backupProtectedItems", "backupManagementType eq 'Nope'").statusCode(400)
                .body("error.code", equalTo("BMSUserErrorInvalidInput"));
    }

    @Test
    void aSecondDeleteDoesNotKeepAnItemLonger() {
        protect();
        succeeds(delete(ITEM));
        String deletedAt = get(ITEM).extract().path("properties.deferredDeleteTimeInUTC");
        succeeds(delete(ITEM));
        get(ITEM).body("properties.deferredDeleteTimeInUTC", equalTo(deletedAt));
    }

    @Test
    void aDeletedItemIsGoneAfterItsDays() {
        Instant deletedAt = Instant.parse("2027-01-02T06:57:59Z");
        ProtectedItem item = new ProtectedItem(ANSWERED_ID, VM, "1", "IRPending", "DefaultPolicy", "V1", null, null, 0);
        assertFalse(ProtectedItems.expired(item, Instant.MAX));
        ProtectedItem deleted = item.deleted(deletedAt.toString(), 14);
        assertFalse(ProtectedItems.expired(deleted, deletedAt.plus(Duration.ofDays(14)).minusSeconds(1)));
        assertTrue(ProtectedItems.expired(deleted, deletedAt.plus(Duration.ofDays(14))));
    }

    @Test
    void azureLooksForThePolicyByNameAlone() {
        putVault(OTHER, "eastus2", "Disabled", 14);
        succeeds(put(ITEM.replace("/Azure/", "/Nope/"), BY_DEFAULT.replace("vault1/backup", "vault2/backup")));
        get(ITEM).statusCode(200).body("id", equalTo(ANSWERED_ID))
                .body("properties.policyId", equalTo(VAULT + "/backupPolicies/DefaultPolicy"));
    }

    @Test
    void aMachineHasOneVault() {
        protect();
        putVault(OTHER, "eastus2", "Disabled", 14);
        put(OTHER + ITEM_PATH, BY_DEFAULT).then().statusCode(409)
                .body("error.code", equalTo("BMSUserErrorContainerIsAlreadyRegisteredWithAnotherVault"))
                .body("error.message", containsString("registered\\registering"));
        succeeds(delete(ITEM));
        succeeds(put(OTHER + ITEM_PATH, BY_DEFAULT));
        get(ITEM).statusCode(200).body("properties.isScheduledForDeferredDelete", equalTo(true));
        // Inferred.
        put(ITEM, "\"isRehydrate\": true, " + SOURCE).then().statusCode(409);
        succeeds(delete(OTHER + ITEM_PATH));
        succeeds(put(ITEM, "\"isRehydrate\": true, " + SOURCE));
    }

    @Test
    void aPolicyCanBeReplacedButNotByAStandardOneAfterAnEnhancedOne() {
        protect();
        String dataId = get(ITEM).extract().path("properties.protectedItemDataId");
        succeeds(put(ITEM, policy("EnhancedPolicy") + ", " + SOURCE));
        get(ITEM).body("properties.policyName", equalTo("EnhancedPolicy")).body("properties.policyType", equalTo("V2"))
                .body("properties.protectedItemDataId", equalTo(dataId));
        list("backupJobs", "").body("value.properties.operation",
                contains("MigrateToEnhancedPolicy", "ConfigureBackup"));
        // Only the first move is a migration.
        succeeds(put(ITEM, policy("EnhancedPolicy") + ", " + SOURCE));
        list("backupJobs", "").body("value[0].properties.operation", equalTo("ConfigureBackup"));
        fails(put(ITEM, BY_DEFAULT), "UserErrorMigrationToStandardPolicyNotAllowed");
        succeeds(put(ITEM, "\"protectionState\": \"ProtectionStopped\", " + SOURCE));
        fails(put(ITEM, BY_DEFAULT), "UserErrorMigrationToStandardPolicyNotAllowed");
        get(ITEM).body(STATE, equalTo("ProtectionStopped")).body("properties.policyType", equalTo("V2"));
    }

    @Test
    void protectionStopsAndStartsAgain() {
        protect();
        policyCounts(1);
        // As the Azure CLI sends it.
        succeeds(put(ITEM, "\"protectionState\": \"ProtectionStopped\", \"policyId\": \"\", " + SOURCE));
        get(ITEM).body(STATE, equalTo("ProtectionStopped")).body("properties.policyId", equalTo(""))
                .body("properties.policyName", equalTo(""));
        policyCounts(0);
        list("backupJobs", "").body("value[0].properties.operation", equalTo("DisableBackup"));
        protect();
        get(ITEM).body(STATE, equalTo("IRPending")).body("properties.policyName", equalTo("DefaultPolicy"));
    }

    private static void policyCounts(int items) {
        given().when().get(VAULT + "/backupPolicies/DefaultPolicy" + LISTS).then().statusCode(200)
                .body("properties.protectedItemsCount", equalTo(items));
        given().when().get(VAULT + "/backupPolicies" + LISTS).then().statusCode(200)
                .body("value.find { it.name == 'DefaultPolicy' }.properties.protectedItemsCount", equalTo(items));
    }

    /** What an immutable vault accepts and refuses is documented, not recorded. */
    @Test
    void anImmutableVaultKeepsItsBackups() {
        protect();
        String suspend = "\"protectionState\": \"BackupsSuspended\", " + SOURCE;
        refuses(put(ITEM, suspend), "UserErrorOperationDeniedOnImmutableItem");
        putVault(VAULT, "eastus2", "Unlocked", 14);
        succeeds(put(ITEM, suspend));
        get(ITEM).body(STATE, equalTo("BackupsSuspended"));
        refuses(delete(ITEM), "UserErrorOperationDeniedOnImmutableItem");
        succeeds(put(ITEM, policy("EnhancedPolicy") + ", " + SOURCE));
        given().contentType("application/json").body(given().when().get(VAULT + "/backupPolicies/EnhancedPolicy"
                + LISTS).asString().replace("\"count\":30", "\"count\":29"))
                .when().put(VAULT + "/backupPolicies/shorter" + LISTS).then().statusCode(200);
        refuses(put(ITEM, policy("shorter") + ", " + SOURCE),
                "UserErrorModifyPolicyOrProtectionWithReducedRetentionNotSupported");
        putVault(VAULT, "eastus2", "Disabled", 14);
        succeeds(put(ITEM, policy("shorter") + ", " + SOURCE));
        succeeds(delete(ITEM));
    }

    @Test
    void aDeletedItemIsKept() {
        delete(ITEM).then().statusCode(204);
        protect();
        Response deleted = delete(ITEM);
        succeeds(deleted);
        given().when().get(deleted.getHeader("Location")).then().statusCode(204);
        get(ITEM).statusCode(200).body(STATE, equalTo("ProtectionStopped")).body("properties.policyId", equalTo(""))
                .body("properties.isScheduledForDeferredDelete", equalTo(true))
                .body("properties.deferredDeleteTimeInUTC", matchesPattern(TIME))
                .body("properties.deferredDeleteTimeRemaining", matchesPattern("13\\.23:59:\\d\\d\\.\\d{7}"))
                .body("properties.softDeleteRetentionPeriod", equalTo(14));
        policyCounts(0);
        list("backupJobs", "").body("value[0].properties.operation", equalTo("DeleteBackupData"));
        list("backupProtectedItems", "").body("value.id", contains(ANSWERED_ID));
        list("backupProtectionContainers", VMS_ONLY)
                .body("value.properties.registrationStatus", contains("SoftDeleted"));
        succeeds(delete(ITEM));
        refuses(put(ITEM, BY_DEFAULT), "BMSUserErrorDataSourceInDeferredDeleteState");
        succeeds(put(ITEM, "\"isRehydrate\": true, " + SOURCE));
        get(ITEM).body(STATE, equalTo("ProtectionStopped")).body("properties.softDeleteRetentionPeriod", equalTo(0))
                .body("properties", not(hasKey("isScheduledForDeferredDelete")));
        list("backupJobs", "").body("value[0].properties.operation", equalTo("Undelete"));
        refuses(put(ITEM, "\"isRehydrate\": true"), "BMSUserErrorDeferredDeletedDataSourceObjectNotFound");
    }

    /** Recorded with the 14 days of a new vault. */
    @Test
    void theVaultSaysForHowLong() {
        putVault(VAULT, "eastus2", "Disabled", 30);
        protect();
        succeeds(delete(ITEM));
        get(ITEM).body("properties.softDeleteRetentionPeriod", equalTo(30))
                .body("properties.deferredDeleteTimeRemaining", containsString("29.23:59:"));
    }

    @Test
    void theListsOfAVault() {
        list("backupProtectedItems", "").statusCode(200).body("value", empty());
        list("backupProtectionContainers", VMS_ONLY).statusCode(200).body("value", empty());
        String container = VAULT + "/backupFabrics/Azure" + CONTAINER + LISTS;
        given().when().get(container).then().statusCode(404);
        given().when().get(ITEM + "/recoveryPoints" + API).then().statusCode(404);
        protect();
        for (String filter : new String[] {"", VMS_ONLY, VMS_ONLY + " and itemType eq 'VM'"}) {
            list("backupProtectedItems", filter).statusCode(200).body("value.id", contains(ANSWERED_ID));
        }
        list("backupProtectedItems", "backupManagementType eq 'AzureWorkload'").body("value", empty());
        list("backupProtectedItems", VMS_ONLY + " and itemType eq 'SQLDataBase'").body("value", empty());
        list("backupProtectedItems", VMS_ONLY + " and isDeferredDeleted eq 'true'").statusCode(400)
                .body("error.code", equalTo("BMSUserErrorInvalidInput"));
        list("backupProtectionContainers", "").statusCode(400)
                .body("error.code", equalTo("BMSUserErrorInvalidInput"));
        list("backupProtectionContainers", VMS_ONLY).statusCode(200)
                .body("value[0].id", endsWith("/protectionContainers/IaasVMContainer;iaasvmcontainerv2;rg;vm1"))
                .body("value[0].name", equalTo("IaasVMContainer;iaasvmcontainerv2;rg;vm1"))
                .body("value[0].type", equalTo("Microsoft.RecoveryServices/vaults/backupFabrics/protectionContainers"))
                .body("value[0].properties.virtualMachineId", equalTo(VM))
                .body("value[0].properties.resourceGroup", equalTo("rg"))
                .body("value[0].properties.registrationStatus", equalTo("Registered"))
                .body("value[0].properties.containerType", equalTo("Microsoft.Compute/virtualMachines"));
        // The Azure CLI filters on these, and asks for the resource guards. The status is inferred.
        list("backupResourceGuardProxies", "").statusCode(200).body("value", empty());
        list("backupProtectionContainers", VMS_ONLY + " and status eq 'Registered' and friendlyName eq 'vm1'")
                .body("value", hasSize(1));
        list("backupProtectionContainers", VMS_ONLY + " and friendlyName eq 'vm2'").body("value", empty());
        list("backupProtectionContainers", VMS_ONLY + " and status eq 'SoftDeleted'").body("value", empty());
        list("backupProtectionContainers", "backupManagementType eq 'AzureWorkload'").statusCode(200)
                .body("value", empty());
        given().when().get(container).then().statusCode(400)
                .body("error.code", equalTo("UserErrorOperationNotSupportedByProvider"));
        given().when().get(ITEM + "/recoveryPoints" + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void aVaultFindsTheMachinesToProtect() {
        putMachine("far", "westus2");
        Response refresh = given().when().post(VAULT + "/backupFabrics/Azure/refreshContainers" + LISTS);
        operation(refresh).body("status", equalTo("Succeeded")).body("startTime", matchesPattern(TIME))
                .body("id", containsString("/backupFabrics/Azure/operationsStatus/"));
        given().when().get(refresh.getHeader("Location")).then().statusCode(204);
        list("backupProtectableItems", VMS_ONLY).statusCode(200).body("value", hasSize(1))
                .body("value[0].id", endsWith("/IaasVMContainer;iaasvmcontainerv2;rg;vm1/protectableItems/"
                        + "vm;iaasvmcontainerv2;rg;vm1"))
                .body("value[0].name", equalTo("iaasvmcontainerv2;rg;vm1"))
                .body("value[0].properties.virtualMachineId", equalTo(VM))
                .body("value[0].properties.friendlyName", equalTo("vm1"))
                .body("value[0].properties.protectableItemType", equalTo("Microsoft.Compute/virtualMachines"))
                .body("value[0].properties.protectionState", equalTo("NotProtected"));
        protect();
        list("backupProtectableItems", VMS_ONLY).statusCode(200).body("value", empty());
        succeeds(delete(ITEM));
        list("backupProtectableItems", VMS_ONLY).body("value", hasSize(1));
        list("backupProtectableItems", "").statusCode(400)
                .body("error.code", equalTo("BMSUserErrorInvalidInput"));
    }

    @Test
    void namesKeepTheirCaseButForAMachineToProtect() {
        putMachine("Vm-Two", "eastus2");
        list("backupProtectableItems", VMS_ONLY + " ").body("value.name",
                containsInAnyOrder("iaasvmcontainerv2;rg;vm1", "iaasvmcontainerv2;rg;vm-two"))
                .body("value.properties.friendlyName", containsInAnyOrder("vm1", "Vm-Two"));
        String source = policy("DefaultPolicy") + ", " + SOURCE.replace("vm1", "Vm-Two");
        succeeds(put(ITEM.replace("vm1", "Vm-Two"), source));
        get(ITEM.replace("vm1", "vm-two")).statusCode(200)
                .body("name", equalTo("VM;iaasvmcontainerv2;rg;Vm-Two"))
                .body("properties.containerName", equalTo("iaasvmcontainerv2;rg;Vm-Two"));
    }

    @Test
    void aVaultThatProtectsAMachineIsNotDeleted() {
        protect();
        String status = given().when().delete(VAULT + "?api-version=2025-08-01").then().statusCode(202)
                .extract().header("Azure-AsyncOperation");
        given().when().get(status).then().statusCode(200).body("status", equalTo("Failed"))
                .body("error.code", equalTo("BMSUserErrorVaultDeletionNotAllowed"))
                .body("error.message", equalTo("Recovery Services Vault cannot be deleted as there are existing "
                        + "resources within the vault.  : vm1"));
        get(ITEM).statusCode(200);
        succeeds(delete(ITEM));
        given().when().delete(VAULT + "?api-version=2025-08-01").then().statusCode(202);
        given().when().get(VAULT + "?api-version=2025-08-01").then().statusCode(404);
        putVault(VAULT, "eastus2", "Disabled", 14);
        get(ITEM).statusCode(404);
        list("backupJobs", "").body("value", empty());
    }

    @Test
    void aPolicyInUseIsNotDeleted() {
        protect();
        String policy = VAULT + "/backupPolicies/DefaultPolicy" + LISTS;
        refuses(given().when().delete(policy), "BMSUserErrorPolicyObjectInUse");
        succeeds(put(ITEM, "\"protectionState\": \"ProtectionStopped\", " + SOURCE));
        given().when().delete(policy).then().statusCode(200);
    }

    @ParameterizedTest
    @CsvSource({"/backupJobs", "/backupProtectedItems", "/backupProtectionContainers", "/backupProtectableItems",
            "/backupOperations/x", "/backupFabrics/Azure/operationResults/x"})
    void theListsAreReadOnly(String path) {
        given().when().delete(VAULT + path + LISTS).then().statusCode(405);
    }
}
