package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * {@code Microsoft.SqlVirtualMachine/sqlVirtualMachines} at 2023-10-01, the version azurerm uses, as
 * {@link VmSqlVirtualMachines} serves it. Unless a test says otherwise, the expected answers are the ones Azure gave
 * the same requests on a VM made from the SQL Server 2022 Developer image.
 */
@QuarkusTest
class VmSqlVirtualMachinesTest {

    private static final String SUB = "sub-sqlvm";
    private static final String GROUP = "/subscriptions/" + SUB + "/resourceGroups/rg-sqlvm";
    private static final String VMS = GROUP + "/providers/Microsoft.Compute/virtualMachines";
    private static final String SQL_VMS = GROUP + "/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines";
    private static final String SQL_VM = SQL_VMS + "/sqlvm1";
    private static final String API = "?api-version=2023-10-01";
    private static final String EXPAND = API + "&$expand=*";
    private static final String VM_API = "?api-version=2024-03-01";
    private static final String PATCHING = "\"autoPatchingSettings\":{\"enable\":true,\"dayOfWeek\":\"Sunday\","
        + "\"maintenanceWindowStartingHour\":2,\"maintenanceWindowDuration\":45}";
    private static final String CONNECTIVITY = "\"serverConfigurationsManagementSettings\":"
        + "{\"sqlConnectivityUpdateSettings\":{\"connectivityType\":\"PRIVATE\",\"port\":80}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        vm("sqlvm1", "MicrosoftSQLServer", "sql2022-ws2022", "sqldev-gen2");
    }

    private static void vm(String name, String publisher, String offer, String sku) {
        send("PUT", VMS + "/" + name + VM_API, "{\"location\":\"eastus2\",\"properties\":{\"storageProfile\":"
            + "{\"imageReference\":{\"publisher\":\"" + publisher + "\",\"offer\":\"" + offer + "\",\"sku\":\"" + sku
            + "\",\"version\":\"latest\"}}}}").statusCode(201);
    }

    private static ValidatableResponse send(String method, String path, String body) {
        return given().urlEncodingEnabled(false).contentType(ContentType.JSON).body(body).when().request(method, path)
            .then().log().ifValidationFails();
    }

    private static ValidatableResponse get(String path) {
        return given().urlEncodingEnabled(false).when().get(path).then().log().ifValidationFails();
    }

    private static String body(String vm, String settings) {
        return "{\"location\":\"eastus2\",\"properties\":{\"virtualMachineResourceId\":\"" + VMS + "/" + vm + "\""
            + (settings.isEmpty() ? "" : "," + settings) + "}}";
    }

    private static ValidatableResponse put(String settings) {
        return send("PUT", SQL_VM + API, body("sqlvm1", settings));
    }

    private static ValidatableResponse refused(ValidatableResponse response, int status, String code, String message) {
        return response.statusCode(status).body("error.code", equalTo(code)).body("error.message", equalTo(message));
    }

    private static ValidatableResponse missing(ValidatableResponse response, String name) {
        return refused(response, 404, "ResourceNotFound", "The Resource 'Microsoft.SqlVirtualMachine/SqlVirtualMachines/"
            + name + "' under resource group 'rg-sqlvm' was not found. For more details please go to "
            + "https://aka.ms/ARMResourceNotFoundFix");
    }

    @Test
    void aRegistrationWithNoSettingsIsLightWeight() {
        String recorded = "{\"properties\":{\"virtualMachineResourceId\":\"" + VMS + "/sqlvm1\","
            + "\"provisioningState\":\"Succeeded\",\"sqlImageOffer\":\"SQL2022-WS2022\","
            + "\"sqlServerLicenseType\":\"PAYG\",\"sqlManagement\":\"LightWeight\",\"leastPrivilegeMode\":\"NotSet\","
            + "\"sqlImageSku\":\"Developer\",\"enableAutomaticUpgrade\":true,\"osType\":\"Windows\"},"
            + "\"location\":\"eastus2\",\"tags\":{\"a\":\"1\"},\"id\":\"" + SQL_VM + "\",\"name\":\"sqlvm1\","
            + "\"type\":\"Microsoft.SqlVirtualMachine/sqlVirtualMachines\"}";
        Map<String, Object> expected = JsonPath.from(recorded).getMap("$");

        send("PUT", SQL_VM + API, body("sqlvm1", "").replace("}}", "},\"tags\":{\"a\":\"1\"}}"))
            .statusCode(201).body("$", equalTo(expected));
        get(SQL_VM + API).statusCode(200).body("$", equalTo(expected));
        get(SQL_VM + EXPAND).statusCode(200).body("$", equalTo(expected));
        get(SQL_VMS + API).statusCode(200).body("value", equalTo(List.of(expected)));
        get(SQL_VMS.replace("sqlVirtualMachines", "SQLVIRTUALMACHINES") + "/SQLVM1" + API)
            .statusCode(200).body("$", equalTo(expected));
        get("/subscriptions/" + SUB + "/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines" + API)
            .statusCode(200).body("value.id", contains(SQL_VM));
    }

    /** The recording: a PUT with patching, then one with connectivity alone, then a GET that expands. */
    @Test
    void settingsAreKeptAndAnsweredOnlyWhenExpanded() {
        put("").statusCode(201);
        put(PATCHING).statusCode(200).body("properties.sqlManagement", equalTo("Full"))
            .body("properties", not(hasKey("autoPatchingSettings")));
        put(CONNECTIVITY).statusCode(200);

        String recorded = "{\"autoPatchingSettings\":{\"enable\":true,\"dayOfWeek\":\"Sunday\","
            + "\"maintenanceWindowStartingHour\":2,\"maintenanceWindowDuration\":45,\"additionalVmPatch\":\"WUMU\"},"
            + "\"autoBackupSettings\":{\"enable\":false},\"keyVaultCredentialSettings\":{\"enable\":false},"
            + "\"serverConfigurationsManagementSettings\":{\"sqlConnectivityUpdateSettings\":"
            + "{\"connectivityType\":\"PRIVATE\",\"port\":80},\"sqlWorkloadTypeUpdateSettings\":{},"
            + "\"sqlStorageUpdateSettings\":{},\"additionalFeaturesServerConfigurations\":{},"
            + "\"sqlInstanceSettings\":{}},\"storageConfigurationSettings\":{\"sqlDataSettings\":{},"
            + "\"sqlLogSettings\":{},\"sqlTempDbSettings\":{},\"sqlSystemDbOnDataDisk\":false},"
            + "\"assessmentSettings\":{\"enable\":false,\"runImmediately\":false,\"schedule\":{}},"
            + "\"virtualMachineResourceId\":\"" + VMS + "/sqlvm1\",\"provisioningState\":\"Succeeded\","
            + "\"sqlImageOffer\":\"SQL2022-WS2022\",\"sqlServerLicenseType\":\"PAYG\",\"sqlManagement\":\"Full\","
            + "\"leastPrivilegeMode\":\"Enabled\",\"sqlImageSku\":\"Developer\",\"enableAutomaticUpgrade\":true,"
            + "\"osType\":\"Windows\"}";
        get(SQL_VM + EXPAND).statusCode(200).body("properties", equalTo(JsonPath.from(recorded).getMap("$")));
        get(SQL_VM + API).statusCode(200).body("properties", not(hasKey("autoPatchingSettings")))
            .body("properties", not(hasKey("serverConfigurationsManagementSettings")));
    }

    /** azurerm keeps these from its configuration, because Azure does not answer them. */
    @Test
    void secretsAreNeverAnswered() {
        put("\"autoBackupSettings\":{\"enable\":true,\"retentionPeriod\":7,\"storageAccountUrl\":\"https://hidden/\","
            + "\"storageAccessKey\":\"hidden\",\"password\":\"hidden\",\"enableEncryption\":true},"
            + "\"keyVaultCredentialSettings\":{\"enable\":true,\"credentialName\":\"cred\",\"azureKeyVaultUrl\":"
            + "\"https://hidden/\",\"servicePrincipalName\":\"hidden\",\"servicePrincipalSecret\":\"hidden\"},"
            + "\"storageConfigurationSettings\":{\"sqlDataSettings\":{\"storageAccessKey\":\"hidden\"}},"
            + "\"wsfcDomainCredentials\":{\"sqlServiceAccountPassword\":\"hidden\"},"
            + "\"serverConfigurationsManagementSettings\":{\"sqlConnectivityUpdateSettings\":{\"port\":1433,"
            + "\"sqlAuthUpdateUserName\":\"hidden\",\"sqlAuthUpdatePassword\":\"hidden\"}}").statusCode(201);

        String answered = get(SQL_VM + EXPAND).statusCode(200)
            .body("properties.autoBackupSettings.retentionPeriod", equalTo(7))
            .body("properties.autoBackupSettings.enableEncryption", equalTo(true))
            .body("properties.keyVaultCredentialSettings.credentialName", equalTo("cred"))
            .body("properties.serverConfigurationsManagementSettings.sqlConnectivityUpdateSettings.port", equalTo(1433))
            .extract().asString();
        assertThat(answered, not(containsString("hidden")));
    }

    /** From azurerm's acceptance tests, which read the workload type back from the server settings. */
    @Test
    void storageSettingsAreAnsweredWithTheirWorkloadType() {
        put("\"storageConfigurationSettings\":{\"diskConfigurationType\":\"NEW\",\"storageWorkloadType\":\"OLTP\","
            + "\"sqlDataSettings\":{\"luns\":[0],\"defaultFilePath\":\"F:\\\\data\"}}").statusCode(201);

        get(SQL_VM + EXPAND).statusCode(200)
            .body("properties.storageConfigurationSettings.sqlDataSettings.luns", contains(0))
            .body("properties.storageConfigurationSettings.sqlLogSettings", anEmptyMap())
            .body("properties.serverConfigurationsManagementSettings.sqlWorkloadTypeUpdateSettings.sqlWorkloadType",
                equalTo("OLTP"));
    }

    @Test
    void aStorageUpdateKeepsTheGroupsItLeavesOut() {
        put("\"storageConfigurationSettings\":{\"storageWorkloadType\":\"OLTP\",\"sqlDataSettings\":"
            + "{\"luns\":[0],\"defaultFilePath\":\"F:\\\\data\"}}").statusCode(201);
        put("\"storageConfigurationSettings\":{\"sqlLogSettings\":{\"luns\":[1]}}").statusCode(200);

        get(SQL_VM + EXPAND).statusCode(200)
            .body("properties.storageConfigurationSettings.sqlDataSettings.luns", contains(0))
            .body("properties.storageConfigurationSettings.sqlDataSettings.defaultFilePath", equalTo("F:\\data"))
            .body("properties.storageConfigurationSettings.sqlLogSettings.luns", contains(1))
            .body("properties.storageConfigurationSettings.storageWorkloadType", equalTo("OLTP"));
    }

    /** Azure was asked for the text and the fraction, and for an hour of 24; the others follow from its JSON reader. */
    @ParameterizedTest
    @CsvSource({"'\"two\"',InvalidResourceIdSegment", "true,InvalidResourceIdSegment",
        "4294967298,InvalidResourceIdSegment", "18446744073709551618,InvalidResourceIdSegment",
        "-1,ArgumentNotInRange"})
    void anHourOrRetentionThatIsNoIntegerInRangeIsRefused(String value, String code) {
        put("\"autoPatchingSettings\":{\"enable\":true,\"dayOfWeek\":\"Sunday\",\"maintenanceWindowStartingHour\":"
            + value + "}").statusCode(400).body("error.code", equalTo(code));
        put("\"autoBackupSettings\":{\"enable\":true,\"storageAccountUrl\":\"https://x/\",\"retentionPeriod\":"
            + value + "}").statusCode(400).body("error.code", equalTo(code));
    }

    /** Recorded for the members of the first six rows; the rest are the same rule on settings Azure was not asked for. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`\"enableAutomaticUpgrade\":\"bogus\"`|enableAutomaticUpgrade",
        "`\"enableAutomaticUpgrade\":{}`|enableAutomaticUpgrade",
        "`\"enableAutomaticUpgrade\":[]`|enableAutomaticUpgrade",
        "`\"leastPrivilegeMode\":\"Bogus\"`|leastPrivilegeMode", "`\"leastPrivilegeMode\":true`|leastPrivilegeMode",
        "`\"autoPatchingSettings\":5`|autoPatchingSettings", "`\"leastPrivilegeMode\":{}`|leastPrivilegeMode",
        "`\"leastPrivilegeMode\":[]`|leastPrivilegeMode", "`\"sqlImageOffer\":{}`|sqlImageOffer",
        "`\"assessmentSettings\":{\"enable\":[]}`|assessmentSettings.enable",
        "`\"storageConfigurationSettings\":{\"sqlTempDbSettings\":{\"dataFileCount\":{}}}`|storageConfigurationSettings.sqlTempDbSettings.dataFileCount"
    })
    void aMemberOfTheWrongTypeIsRefusedAndNothingIsStored(String settings, String member) {
        String message = "The 'parameters.properties." + member + "' segment in the url is invalid.";
        refused(put(settings), 400, "InvalidResourceIdSegment", message);
        missing(get(SQL_VM + API), "sqlvm1");
        put(PATCHING + ",\"enableAutomaticUpgrade\":false").statusCode(201);
        Map<String, Object> before = get(SQL_VM + EXPAND).extract().jsonPath().getMap("$");

        refused(put(settings), 400, "InvalidResourceIdSegment", message)
            .body("error.details[0].target", equalTo("parameters.properties." + member));

        get(SQL_VM + EXPAND).statusCode(200).body("$", equalTo(before));
    }

    @Test
    void aValueAzureReadsLenientlyIsStoredAsItsType() {
        put("\"enableAutomaticUpgrade\":\"false\"").statusCode(201)
            .body("properties.enableAutomaticUpgrade", equalTo(false));
        put("\"enableAutomaticUpgrade\":\"true\"").statusCode(200)
            .body("properties.enableAutomaticUpgrade", equalTo(true));
        put("\"enableAutomaticUpgrade\":0").body("properties.enableAutomaticUpgrade", equalTo(false));
        put("\"enableAutomaticUpgrade\":5").body("properties.enableAutomaticUpgrade", equalTo(true));
        put("\"leastPrivilegeMode\":5").statusCode(200).body("properties.leastPrivilegeMode", equalTo("NotSet"));
        put("\"leastPrivilegeMode\":\"\"").statusCode(200).body("properties.leastPrivilegeMode", equalTo("NotSet"));

        put(PATCHING.replace(":2,", ":2.5,").replace("45", "\"45\"")).statusCode(200);
        get(SQL_VM + EXPAND)
            .body("properties.autoPatchingSettings.maintenanceWindowStartingHour", equalTo(2))
            .body("properties.autoPatchingSettings.maintenanceWindowDuration", equalTo(45));
    }

    @Test
    void theUpgradeAndPrivilegeSettingsAreKeptWhenNull() {
        put("\"enableAutomaticUpgrade\":false").statusCode(201);
        put("\"enableAutomaticUpgrade\":null,\"leastPrivilegeMode\":null").statusCode(200)
            .body("properties.enableAutomaticUpgrade", equalTo(false))
            .body("properties.leastPrivilegeMode", equalTo("NotSet"));
    }

    @Test
    void leastPrivilegeNeedsTheFullMode() {
        put("").statusCode(201);
        refused(put("\"leastPrivilegeMode\":\"enabled\""), 400, "LeastPrivilegeModeEnableNotSupported",
            "Least Privilege mode is not supported on LightWeight or NoAgent extension mode. Please upgrade the Sql "
                + "IaaS Agent to Full mode.");
        get(SQL_VM + API).body("properties.leastPrivilegeMode", equalTo("NotSet"));
        put(PATCHING + ",\"leastPrivilegeMode\":\"enabled\"").statusCode(200)
            .body("properties.leastPrivilegeMode", equalTo("Enabled"));
    }

    @ParameterizedTest
    @CsvSource({"rg-sqlvm,rg-other", "rg-sqlvm,rg-none", "sub-sqlvm,sub-other"})
    void anUpdateCannotNameAnotherVm(String from, String to) {
        String otherVm = VMS.replace("rg-sqlvm", "rg-other") + "/sqlvm1";
        send("PUT", "/subscriptions/sub-other/resourceGroups/rg-sqlvm?api-version=2021-04-01",
            "{\"location\":\"eastus2\"}").statusCode(201);
        send("PUT", otherVm + VM_API, "{\"location\":\"eastus2\",\"properties\":{\"storageProfile\":{\"imageReference\":"
            + "{\"publisher\":\"MicrosoftSQLServer\",\"offer\":\"sql2022-ws2022\",\"sku\":\"web-gen2\","
            + "\"version\":\"latest\"}}}}").statusCode(201);
        put(PATCHING).statusCode(201);
        Map<String, Object> before = get(SQL_VM + EXPAND).extract().jsonPath().getMap("$");

        refused(send("PUT", SQL_VM + API, body("sqlvm1", CONNECTIVITY).replace(from, to)), 400,
            "MismatchSqlVmAndVmRgName", "SQL virtual machine resource group name is not same as the virtual machine "
                + "resource group name provided on VirtualMachineResourceId property.");

        get(SQL_VM + EXPAND).statusCode(200).body("$", equalTo(before));
    }

    @Test
    void theVmIdKeepsItsSpelling() {
        put("").statusCode(201);
        send("PUT", SQL_VM + API, body("SQLVM1", "")).statusCode(200);
        get(SQL_VM + API).body("properties.virtualMachineResourceId", equalTo(VMS + "/sqlvm1"));
    }

    @Test
    void aWriteIsCheckedAgainstItsVm() {
        refused(send("PUT", SQL_VMS + "/nosuch" + API, body("nosuch", "")), 404, "ResourceDoesNotExist",
            "Resource '" + VMS + "/nosuch' does not exist.");
        refused(send("PUT", SQL_VMS + "/other" + API, body("nosuch", "")), 400, "MismatchSqlVmAndVmName",
            "SQL virtual machine name is not same as the virtual machine name provided on VirtualMachineResourceId "
                + "property.");
        refused(send("PUT", SQL_VM + API, body("sqlvm1", "").replace("eastus2", "westus2")), 400,
            "VmLocationMismatch", "Virtual machine location does not match the target region westus2.");
        refused(send("PUT", SQL_VM + API, body("sqlvm1", "").replace("virtualMachines/", "disks/")), 400,
            "InvalidVmResourceIdParameterValue", "Invalid value given for virtual machine resource id. Specify a valid "
                + "value.");
        missing(get(SQL_VM + API), "sqlvm1");
    }

    @Test
    void aMalformedWriteIsRefusedBeforeItsVmIsLookedUp() {
        String path = SQL_VMS + "/nosuch" + API;
        refused(send("PUT", path, "{\"properties\":{\"virtualMachineResourceId\":\"" + VMS + "/nosuch\"}}"), 400,
            "LocationRequired", "The location property is required for this definition.");
        refused(send("PUT", path, "{\"location\":\"eastus2\"}"), 400, "InvalidParameterValue",
            "Invalid value given for parameter 'properties'. Specify a valid parameter value.");
        refused(send("PUT", path, "{\"location\":\"eastus2\",\"properties\":{}}"), 400, "InvalidArgument",
            "Invalid argument 'virtualMachineResourceId'.");
        refused(send("PUT", path, body("nosuch", "").replace(VMS + "/nosuch", "nosuch")), 400,
            "LinkedInvalidPropertyId", "Property id 'nosuch' at path 'properties.virtualMachineResourceId' is invalid. "
                + "Expect fully qualified resource Id that start with '/subscriptions/{subscriptionId}' or "
                + "'/providers/{resourceProviderNamespace}/'.");
        refused(send("PUT", path, body("nosuch", "").replace("\"" + VMS + "/nosuch\"", "5")), 400,
            "LinkedAuthorizationFailed", "The client has permission to perform action "
                + "'Microsoft.SqlVirtualMachine/sqlVirtualMachines/write' on scope '" + SQL_VMS + "/nosuch'; however, "
                + "the linked  property 'properties.virtualMachineResourceId' has values which are of invalid types "
                + "'Integer'. The values can only be of type 'String' or Null.");
        refused(send("PUT", path, body("nosuch", "\"sqlServerLicenseType\":\"Bogus\"")), 400,
            "InvalidResourceIdSegment",
            "The 'parameters.properties.sqlServerLicenseType' segment in the url is invalid.")
            .body("error.details[0].target", equalTo("parameters.properties.sqlServerLicenseType"));
        send("PUT", path, "{").statusCode(400).body("error.code", equalTo("InvalidRequestContent"));
        send("PUT", path, body("nosuch", "\"autoPatchingSettings\":5")).statusCode(400)
            .body("error.code", equalTo("InvalidResourceIdSegment"));
        send("PUT", path, body("nosuch", "\"leastPrivilegeMode\":true")).statusCode(400)
            .body("error.code", equalTo("InvalidResourceIdSegment"));
    }

    /** A VM that was not made from a SQL Server image has no license to take, so a write has to name it. */
    @Test
    void aVmWithoutASqlImageNeedsALicenseType() {
        vm("plain1", "Canonical", "ubuntu-24_04-lts", "server");
        String path = SQL_VMS + "/plain1" + API;

        refused(send("PUT", path, body("plain1", "")), 400, "SqlLicenseTypeMissing", "Please specify license type for "
            + "Sql Virtual Machine. The property is 'SqlServerLicenceType' and allowed values are PAYG, AHUB and DR.");
        send("PUT", path, body("plain1", "\"sqlServerLicenseType\":\"ahub\"")).statusCode(201)
            .body("properties.sqlServerLicenseType", equalTo("AHUB"))
            .body("properties", not(hasKey("sqlImageOffer")))
            .body("properties.sqlImageSku", equalTo("Unknown"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`\"sqlImageSku\":\"Bogus\"`|InvalidResourceIdSegment|The 'parameters.properties.sqlImageSku' segment in the url is invalid.",
        "`\"sqlManagement\":\"Bogus\"`|InvalidResourceIdSegment|The 'parameters.properties.sqlManagement' segment in the url is invalid.",
        "`\"autoPatchingSettings\":{\"enable\":true}`|InvalidArgument|Invalid argument 'autoPatchingSettingsDayOfWeek'.",
        "`\"autoPatchingSettings\":{\"enable\":true,\"dayOfWeek\":\"Someday\"}`|ArgumentNotInRange|Argument 'autoPatchingSettingsDayOfWeek' not in range.",
        "`\"autoPatchingSettings\":{\"enable\":true,\"dayOfWeek\":\"Sunday\",\"maintenanceWindowStartingHour\":24}`|ArgumentNotInRange|Argument 'autoPatchingSettingsMaintenanceWindowStartingHour' not in range.",
        "`\"autoBackupSettings\":{\"enable\":true,\"retentionPeriod\":7}`|InvalidArgument|Invalid argument 'autoBackupSettingsStorageAccountUrl'.",
        "`\"autoBackupSettings\":{\"enable\":true,\"retentionPeriod\":91,\"storageAccountUrl\":\"https://x/\"}`|ArgumentNotInRange|Argument 'autoBackupSettingsRetentionPeriod' not in range.",
        "`\"keyVaultCredentialSettings\":{\"enable\":true}`|InvalidArgument|Invalid argument 'keyVaultCredentialSettingsCredentialName'.",
        "`\"serverConfigurationsManagementSettings\":{\"sqlConnectivityUpdateSettings\":{\"connectivityType\":\"Bogus\"}}`|InvalidResourceIdSegment|The 'parameters.properties.serverConfigurationsManagementSettings.sqlConnectivityUpdateSettings.connectivityType' segment in the url is invalid.",
        "`\"serverConfigurationsManagementSettings\":{\"sqlInstanceSettings\":{\"collation\":\"SQL_Latin1_General_CP1_CI_AS\"}}`|SqlServerSettingCollationNotAllowedToUpdate|SQL Server collation is not allowed to be updated in manageability."
    })
    void aSettingAzureRefusesChangesNothing(String settings, String code, String message) {
        put("").statusCode(201);

        refused(put(settings), 400, code, message);

        get(SQL_VM + API).statusCode(200).body("properties.sqlManagement", equalTo("LightWeight"))
            .body("properties.provisioningState", equalTo("Succeeded"));
    }

    /** azurerm sends the collation with every update, and changes it only by replacing the resource. */
    @Test
    void aCollationSetOnCreateCanBeSentAgain() {
        String instance = "\"serverConfigurationsManagementSettings\":{\"sqlInstanceSettings\":{\"collation\":"
            + "\"SQL_Latin1_General_CP1_CI_AS\",\"maxDop\":%d}}";
        put(instance.formatted(2)).statusCode(201);
        put(instance.formatted(4)).statusCode(200);

        get(SQL_VM + EXPAND).body("properties.serverConfigurationsManagementSettings.sqlInstanceSettings.maxDop",
            equalTo(4));
        put("\"serverConfigurationsManagementSettings\":{\"sqlInstanceSettings\":{\"maxDop\":8}}").statusCode(200);
        get(SQL_VM + EXPAND)
            .body("properties.serverConfigurationsManagementSettings.sqlInstanceSettings.maxDop", equalTo(8))
            .body("properties.serverConfigurationsManagementSettings.sqlInstanceSettings.collation",
                equalTo("SQL_Latin1_General_CP1_CI_AS"));
        put(instance.formatted(8)).statusCode(200);
        put(instance.formatted(4).replace("CI_AS", "CS_AS")).statusCode(400)
            .body("error.code", equalTo("SqlServerSettingCollationNotAllowedToUpdate"));
    }

    @Test
    void aGroupThatDoesNotExistIsRefusedAndAnEmptyOneIsNone() {
        String group = GROUP + "/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachineGroups/nosuch";
        refused(put("\"sqlVirtualMachineGroupResourceId\":\"" + group + "\""), 404,
            "SubscriptionDoesNotHaveSqlVMGroupInResourceGroup", "Subscription '" + SUB + "' does not have SQL virtual "
                + "machine group '" + group + "' in resource group 'rg-sqlvm'.");
        put("\"sqlVirtualMachineGroupResourceId\":\"\",\"sqlServerLicenseType\":\"\"").statusCode(201)
            .body("properties", not(hasKey("sqlVirtualMachineGroupResourceId")))
            .body("properties.sqlServerLicenseType", equalTo("PAYG"));
    }

    @Test
    void theHybridBenefitIsForTheEditionsThatHaveIt() {
        put("").statusCode(201);
        put("\"sqlServerLicenseType\":\"ahub\"").statusCode(400)
            .body("error.code", equalTo("CannotConvertToFreeBenefit"));
        get(SQL_VM + API).body("properties.provisioningState", equalTo("Failed"))
            .body("properties.sqlServerLicenseType", equalTo("PAYG"));
        put("").statusCode(200).body("properties.provisioningState", equalTo("Succeeded"));

        vm("std1", "MicrosoftSQLServer", "sql2022-ws2022", "standard-gen2");
        String path = SQL_VMS + "/std1" + API;
        send("PUT", path, body("std1", "")).statusCode(201).body("properties.sqlImageSku", equalTo("Standard"));
        send("PUT", path, body("std1", "\"sqlServerLicenseType\":\"AHUB\"")).statusCode(200)
            .body("properties.sqlServerLicenseType", equalTo("AHUB"));
        send("PUT", path, body("std1", "")).statusCode(200)
            .body("properties.sqlServerLicenseType", equalTo("AHUB"));
    }

    @Test
    void aPatchReplacesTheTagsAndTakesNothingElse() {
        String missing = "Missing parameters for PATCH request. Approved values: tags, additionalVmPatch.";
        missing(send("PATCH", SQL_VM + API, "{\"tags\":{\"a\":\"1\"}}"), "sqlvm1");
        send("PUT", SQL_VM + API, body("sqlvm1", PATCHING).replace("}}}", "}},\"tags\":{\"a\":\"1\"}}")).statusCode(201)
            .body("tags", equalTo(Map.of("a", "1")));

        send("PATCH", SQL_VM + API, "{\"tags\":{\"b\":\"2\"}}").statusCode(200)
            .body("tags", equalTo(Map.of("b", "2")));
        refused(send("PATCH", SQL_VM + API, "{}"), 400, "MissingPatchParameters", missing);
        refused(send("PATCH", SQL_VM + API, "{\"properties\":{\"sqlServerLicenseType\":\"DR\"}}"), 400,
            "MissingPatchParameters", missing);
        get(SQL_VM + EXPAND).body("tags", equalTo(Map.of("b", "2")))
            .body("properties.autoPatchingSettings.enable", equalTo(true));

        put("").statusCode(200).body("$", not(hasKey("tags")));
    }

    @Test
    void aDeleteLeavesTheVm() {
        put("").statusCode(201);

        given().when().delete(SQL_VM + API).then().statusCode(200);

        missing(get(SQL_VM + API), "sqlvm1");
        given().when().delete(SQL_VM + API).then().statusCode(204);
        get(VMS + "/sqlvm1" + VM_API).statusCode(200);
    }

    @Test
    void aVmTakesItsSqlVirtualMachineWithIt() {
        vm("sqlvm2", "MicrosoftSQLServer", "sql2022-ws2022", "web-gen2");
        send("PUT", SQL_VMS + "/sqlvm2" + API, body("sqlvm2", "")).statusCode(201);
        put("").statusCode(201);

        given().when().delete(VMS + "/SQLVM1" + VM_API).then().statusCode(204);

        missing(get(SQL_VM + API), "sqlvm1");
        get(SQL_VMS + API).body("value.name", contains("sqlvm2"));
        vm("sqlvm1", "MicrosoftSQLServer", "sql2022-ws2022", "sqldev-gen2");
        missing(get(SQL_VM + API), "sqlvm1");
    }

    @Test
    void whatIsNotServedAnswersNotFound() {
        send("POST", SQL_VM + "/startAssessment" + API, "{}").statusCode(404);
        get(GROUP + "/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachineGroups" + API).statusCode(404);
    }
}
