package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * {@code Microsoft.Compute/diskEncryptionSets} at 2022-03-02, the version azurerm uses, as
 * {@link VmDiskEncryptionSets} serves it, and the disks that name a set. The expected bodies are the ones Azure
 * answered for the same requests.
 */
@QuarkusTest
class VmDiskEncryptionSetsTest {

    private static final String SUB = "sub-des";
    private static final String RG = "rg-des";
    private static final String API = "?api-version=2022-03-02";
    private static final String DISK_API = "?api-version=2023-04-02";
    private static final String GROUP = "/subscriptions/" + SUB + "/resourceGroups/" + RG;
    private static final String SETS = GROUP + "/providers/Microsoft.Compute/diskEncryptionSets";
    private static final String SET = SETS + "/des1";
    private static final String DISKS = GROUP + "/providers/Microsoft.Compute/disks";
    private static final String VAULT = GROUP + "/providers/Microsoft.KeyVault/vaults/kv1";
    private static final String KEY = "https://kv1.vault.azure.net/keys/des-key/918b6ca8b4e442ef8fdcf7d8caf16637";
    private static final String OTHER_KEY = "https://kv1.vault.azure.net/keys/des-key/813b26115c444cc89000899778127c6e";
    /** A subscription the emulator's directory does not know. */
    private static final String UNKNOWN_SUB = "00000000-0000-4000-8000-0000000000ff";
    private static final String GUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    /** The set's id as Azure answers it in a disk: its resource group in capitals. */
    private static final String SET_IN_DISK = "/subscriptions/" + SUB + "/resourceGroups/RG-DES"
        + "/providers/Microsoft.Compute/diskEncryptionSets/des1";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    /** The set azurerm creates: a system-assigned identity and a versioned key. */
    private static String set(String keyUrl, String extraProperties) {
        return "{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"},\"properties\":{\"activeKey\":"
            + "{\"keyUrl\":\"" + keyUrl + "\"}" + extraProperties + "}}";
    }

    private static ValidatableResponse send(String method, String path, String body) {
        return given().contentType(ContentType.JSON).body(body).when().request(method, path).then().log().ifValidationFails();
    }

    private static ValidatableResponse putSet(String path, String body) {
        return send("PUT", path + API, body);
    }

    private static String disk(String encryption) {
        return "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard_LRS\"},\"properties\":{\"creationData\":"
            + "{\"createOption\":\"Empty\"},\"diskSizeGB\":4,\"encryption\":" + encryption + "}}";
    }

    private static ValidatableResponse putDisk(String name, String encryption) {
        return send("PUT", DISKS + "/" + name + DISK_API, disk(encryption));
    }

    /** The set azurerm creates, with {@code vault} as its key's {@code sourceVault}. */
    private static String withVault(String vault) {
        return set(KEY, "").replace("\"}}}", "\",\"sourceVault\":" + vault + "}}}");
    }

    private static String namingSet(String setId) {
        return "{\"diskEncryptionSetId\":\"" + setId + "\"}";
    }

    @Test
    void aSetIsAnsweredAsAzureFillsItIn() {
        String principal = putSet(SET, set(KEY, ""))
            .statusCode(200)
            .body("name", equalTo("des1"))
            .body("id", equalTo(SET))
            .body("type", equalTo("Microsoft.Compute/diskEncryptionSets"))
            .body("location", equalTo("eastus"))
            .body("$", not(hasKey("tags")))
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", matchesPattern(GUID))
            .body("identity.tenantId", notNullValue())
            .body("properties.activeKey.keyUrl", equalTo(KEY))
            .body("properties.encryptionType", equalTo("EncryptionAtRestWithCustomerKey"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties", not(hasKey("rotationToLatestKeyVersionEnabled")))
            .body("properties", not(hasKey("federatedClientId")))
            .extract().path("identity.principalId");

        given().when().get(SET + API).then().statusCode(200)
            .body("identity.principalId", equalTo(principal))
            .body("properties.encryptionType", equalTo("EncryptionAtRestWithCustomerKey"))
            .body("properties.provisioningState", equalTo("Succeeded"));
    }

    @Test
    void aSetKeepsWhatItWasSentAndDropsWhatIsReadOnly() {
        putSet(SET, "{\"location\":\"eastus\",\"tags\":{\"env\":\"probe\"},\"identity\":{\"type\":\"SystemAssigned\"},"
                + "\"properties\":{\"activeKey\":{\"keyUrl\":\"" + KEY + "\",\"sourceVault\":{\"id\":\"" + VAULT
                + "\"}},\"encryptionType\":\"encryptionatrestwithplatformandcustomerkeys\","
                + "\"rotationToLatestKeyVersionEnabled\":false,\"provisioningState\":\"Failed\","
                + "\"previousKeys\":[{\"keyUrl\":\"x\"}],\"lastKeyRotationTimestamp\":\"2020-01-01T00:00:00Z\"}}")
            .statusCode(200)
            .body("tags.env", equalTo("probe"))
            .body("properties.activeKey.sourceVault.id", equalTo(VAULT))
            .body("properties.activeKey.keyUrl", equalTo(KEY))
            .body("properties.encryptionType", equalTo("EncryptionAtRestWithPlatformAndCustomerKeys"))
            .body("properties.rotationToLatestKeyVersionEnabled", equalTo(false))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties", not(hasKey("previousKeys")))
            .body("properties", not(hasKey("lastKeyRotationTimestamp")));
    }

    @Test
    void aConfidentialVmSetIsAccepted() {
        putSet(SET, set(KEY, ",\"encryptionType\":\"ConfidentialVmEncryptedWithCustomerKey\""))
            .statusCode(200)
            .body("properties.encryptionType", equalTo("ConfidentialVmEncryptedWithCustomerKey"));
    }

    @Test
    void aCreateIsRefusedAsAzureRefusesIt() {
        String keyUrl = "diskEncryptionSet.properties.activeKey.keyUrl";
        Map<String, String> missing = Map.of(
            "{\"location\":\"eastus\",\"properties\":{\"activeKey\":{\"keyUrl\":\"" + KEY + "\"}}}",
            "ResourceIdentity",
            "{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"}}",
            "EncryptionSetProperties",
            "{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"},\"properties\":{}}",
            "diskEncryptionSet.properties.activeKey",
            set("", ""), keyUrl);
        missing.forEach((body, target) -> putSet(SET, body).statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Required parameter '" + target + "' is missing (null)."))
            .body("error.target", equalTo(target)));

        for (String url : new String[] {"not-a-url", "https://kv1.vault.azure.net/keys/des-key"}) {
            putSet(SET, set(url, ",\"rotationToLatestKeyVersionEnabled\":true")).statusCode(400)
                .body("error.code", equalTo("InvalidParameter"))
                .body("error.message", equalTo(url + " is not a valid versioned Key Vault Key URL. It should be in "
                    + "the format https://<vaultEndpoint>/keys/<keyName>/<keyVersion>."))
                .body("error.target", equalTo(keyUrl));
        }

        putSet(SET, "{\"identity\":{\"type\":\"SystemAssigned\"},\"properties\":{\"activeKey\":{\"keyUrl\":\""
                + KEY + "\"}}}").statusCode(400)
            .body("error.code", equalTo("LocationRequired"));
        putSet(SET, set(KEY, ",\"encryptionType\":\"Bogus\"")).statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", startsWith("Error converting value \"Bogus\" to type 'System.Nullable`1"
                + "[Microsoft.WindowsAzure.DiskRP.DiskService.API.EncryptionType]'. Path 'properties.encryptionType'"))
            .body("error.target", equalTo("apiDiskEncryptionSet.properties.encryptionType"));
        putSet(SET, set(KEY, ",\"federatedClientId\":\"not-a-guid\"")).statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("Federated client id can only be set to either 'None' or client id of "
                + "the multi-tenant AAD application."));
    }

    @Test
    void aCreateWithAnIdentityAzureRefusesIsRefused() {
        putSet(SET, set(KEY, "").replace("SystemAssigned", "None")).statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("ResourceIdentity Type must be provided and set to 'SystemAssigned' "
                + "and/or 'UserAssigned'."));
        for (String type : new String[] {"UserAssigned", "SystemAssigned, UserAssigned"}) {
            putSet(SET, set(KEY, "").replace("\"SystemAssigned\"", "\"" + type + "\",\"userAssignedIdentities\":{}"))
                .statusCode(400)
                .body("error.code", equalTo("MissingIdentityIds"))
                .body("error.message", equalTo("The identity ids must not be null or empty for 'UserAssigned' "
                    + "identity type."));
        }
        putSet(SET, set(KEY, "").replace("SystemAssigned", "Bogus")).statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"))
            .body("error.message", containsString("Error converting value \"Bogus\""))
            .body("error.message", containsString("Path 'identity.type'"));
        given().when().get(SET + API).then().statusCode(404);
    }

    @Test
    void aSourceVaultMustBeTheVaultTheKeyIsIn() {
        String other = GROUP + "/providers/Microsoft.KeyVault/vaults/nosuch";
        putSet(SET, set(KEY, "").replace("\"}}}", "\",\"sourceVault\":{\"id\":\"" + other + "\"}}}}"))
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("KeyVaultSecret: " + KEY + " must belong to KeyVault: nosuch"));
        putSet(SET, set(KEY, "").replace("\"}}}", "\",\"sourceVault\":{\"id\":\"\"}}}}"))
            .statusCode(400)
            .body("error.code", equalTo("LinkedInvalidPropertyId"))
            .body("error.message", startsWith("Property id '' at path 'properties.activeKey.sourceVault.id' is "
                + "invalid."));
        putSet(SET, set(KEY, "").replace("\"}}}", "\",\"sourceVault\":{\"id\":\"" + VAULT.toUpperCase() + "\"}}}}"))
            .statusCode(200);
    }

    @Test
    void aSourceVaultIsReadAsAzureReadsIt() {
        putSet(SET, withVault("\"just-a-string\""))
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("Error converting value \"just-a-string\" to type "
                + "'Microsoft.WindowsAzure.DiskRP.DiskService.API.SourceVault'. Path 'properties.activeKey.sourceVault'."))
            .body("error.target", equalTo("apiDiskEncryptionSet.properties.activeKey.sourceVault"));
        putSet(SET, withVault("{}"))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Required parameter 'diskEncryptionSet.properties.activeKey.sourceVault.id' "
                + "is missing (null)."))
            .body("error.target", equalTo("diskEncryptionSet.properties.activeKey.sourceVault.id"));
        putSet(SET, withVault("{\"id\":5}"))
            .statusCode(400)
            .body("error.code", equalTo("LinkedAuthorizationFailed"))
            .body("error.message", equalTo("The client has permission to perform action "
                + "'Microsoft.Compute/diskEncryptionSets/write' on scope '" + SET + "'; however, the linked  property "
                + "'properties.activeKey.sourceVault.id' has values which are of invalid types 'Integer'. The values can "
                + "only be of type 'String' or Null."));
        String notAVault = GROUP + "/providers/Microsoft.Compute/disks/kv1";
        putSet(SET, withVault("{\"id\":\"" + notAVault + "\"}"))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo(notAVault + " is not a valid Key Vault resource Id. It should be in the "
                + "format /subscriptions/<subscriptionId>/resourceGroups/<resourceGroupName>/providers/"
                + "Microsoft.KeyVault/(vaults|managedHSMs)/<vaultName>."))
            .body("error.target", equalTo("diskEncryptionSet.properties.activeKey.sourceVault.id"));
        putSet(SET, withVault("{\"id\":\"/subscriptions/" + UNKNOWN_SUB + "/resourceGroups/rg/providers/"
                + "Microsoft.KeyVault/vaults/kv1\"}"))
            .statusCode(403)
            .body("error.code", equalTo("LinkedAuthorizationFailed"))
            .body("error.message", equalTo("The client has permission to perform action "
                + "'Microsoft.KeyVault/vaults/deploy/action' on scope '" + SET + "', however the linked subscription '"
                + UNKNOWN_SUB + "' was not found. "));
        given().when().get(SET + API).then().statusCode(404);

        String otherGroup = "/subscriptions/" + SUB + "/resourceGroups/other-rg/providers/Microsoft.KeyVault/vaults/kv1";
        putSet(SET, withVault("{\"id\":\"" + otherGroup + "\"}"))
            .statusCode(200)
            .body("properties.activeKey.sourceVault.id", equalTo(otherGroup));
        putSet(SETS + "/des2", withVault("null"))
            .statusCode(200)
            .body("properties.activeKey", equalTo(Map.of("keyUrl", KEY)));
    }

    @Test
    void aRotationFlagIsReadAsAzureReadsIt() {
        putSet(SET, set(KEY, ",\"rotationToLatestKeyVersionEnabled\":\"false\""))
            .statusCode(200)
            .body("properties.rotationToLatestKeyVersionEnabled", equalTo(false));
        putSet(SETS + "/des2", set(KEY, ",\"rotationToLatestKeyVersionEnabled\":1"))
            .statusCode(200)
            .body("properties.rotationToLatestKeyVersionEnabled", equalTo(true));
        putSet(SETS + "/des3", set(KEY, ",\"rotationToLatestKeyVersionEnabled\":{}"))
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("The request message is invalid."));
        given().when().get(SETS + "/des3" + API).then().statusCode(404);

        send("PATCH", SET + API, "{\"properties\":{\"rotationToLatestKeyVersionEnabled\":\"yes\"}}")
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("Could not convert string to boolean: yes. Path "
                + "'properties.rotationToLatestKeyVersionEnabled'."))
            .body("error.target", equalTo("apiDiskEncryptionSet.properties.rotationToLatestKeyVersionEnabled"));
        send("PATCH", SET + API, "{\"properties\":{\"rotationToLatestKeyVersionEnabled\":\"TRUE\"}}")
            .statusCode(200)
            .body("properties.rotationToLatestKeyVersionEnabled", equalTo(true));
    }

    @Test
    void aNameIsCheckedAsAzureChecksIt() {
        for (String name : new String[] {"-ab", "ab-", "_ab", "bad_name!", "a".repeat(81)}) {
            putSet(SETS + "/" + name, set(KEY, "")).statusCode(400)
                .body("error.code", equalTo("InvalidParameter"))
                .body("error.message", equalTo("The value of parameter diskEncryptionSet.name is invalid."))
                .body("error.target", equalTo("diskEncryptionSet.name"));
        }
        for (String name : new String[] {"a_b", "a-b", "a.b", "ab_", "1ab", "a", "b".repeat(80)}) {
            putSet(SETS + "/" + name, set(KEY, "")).statusCode(200).body("name", equalTo(name));
        }
    }

    @Test
    void aReplacementKeepsItsPrincipalAndCannotChangeWhatAzureFixes() {
        String principal = putSet(SET, set(KEY, "")).statusCode(200).extract().path("identity.principalId");
        putSet(SET, set(KEY, ",\"encryptionType\":\"EncryptionAtRestWithPlatformAndCustomerKeys\"")).statusCode(409)
            .body("error.code", equalTo("PropertyChangeNotAllowed"))
            .body("error.message", equalTo("Changing property 'diskEncryptionSet.properties.encryptionType' is not "
                + "allowed."))
            .body("error.target", equalTo("diskEncryptionSet.properties.encryptionType"));
        putSet(SET, set(KEY, "").replace("eastus", "westus")).statusCode(409)
            .body("error.code", equalTo("InvalidResourceLocation"))
            .body("error.message", equalTo("The resource 'des1' already exists in location 'eastus' in resource "
                + "group 'rg-des'. A resource with the same name cannot be created in location 'westus'. Please "
                + "select a new resource name."));
        putSet(SET, set(OTHER_KEY, "").replace("SystemAssigned", "None")).statusCode(409)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("DiskEncryptionSet cannot be updated to a different key when identity "
                + "type is set to 'None'"));
        putSet(SET, set(OTHER_KEY, "")).statusCode(200)
            .body("identity.principalId", equalTo(principal))
            .body("properties.activeKey.keyUrl", equalTo(OTHER_KEY));

        putSet(SET, set(OTHER_KEY, "").replace("SystemAssigned", "None")).statusCode(200)
            .body("$", not(hasKey("identity")));
    }

    @Test
    void aPatchChangesWhatItSends() {
        String principal = putSet(SET, set(KEY, "")).statusCode(200).extract().path("identity.principalId");
        send("PATCH", SET + API, "{\"tags\":{\"a\":\"b\"}}").statusCode(200)
            .body("tags.a", equalTo("b"))
            .body("identity.principalId", equalTo(principal));
        send("PATCH", SET + API, "{\"properties\":{\"activeKey\":{\"keyUrl\":\"" + OTHER_KEY + "\"}}}")
            .statusCode(200).body("properties.activeKey.keyUrl", equalTo(OTHER_KEY));
        send("PATCH", SET + API, "{\"properties\":{\"activeKey\":null}}").statusCode(200)
            .body("properties.activeKey.keyUrl", equalTo(OTHER_KEY));
        send("PATCH", SET + API, "{\"properties\":{\"encryptionType\":\"encryptionatrestwithcustomerkey\"}}")
            .statusCode(200).body("properties.encryptionType", equalTo("EncryptionAtRestWithCustomerKey"));
        send("PATCH", SET + API, "{\"properties\":{\"rotationToLatestKeyVersionEnabled\":true}}").statusCode(200)
            .body("properties.rotationToLatestKeyVersionEnabled", equalTo(true));
        send("PATCH", SET + API, "{}").statusCode(200).body("tags.a", equalTo("b"));

        send("PATCH", SET + API, "{\"identity\":{\"type\":\"None\"}}").statusCode(200)
            .body("$", not(hasKey("identity")));
        send("PATCH", SET + API, "{\"identity\":{\"type\":\"SystemAssigned\"}}").statusCode(200)
            .body("identity.principalId", allOf(matchesPattern(GUID), not(equalTo(principal))));
    }

    @Test
    void aPatchIsRefusedAsAzureRefusesIt() {
        send("PATCH", SETS + "/missing" + API, "{\"tags\":{\"a\":\"b\"}}").statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", equalTo("The Resource 'Microsoft.Compute/diskEncryptionSets/missing' under "
                + "resource group 'rg-des' was not found. For more details please go to "
                + "https://aka.ms/ARMResourceNotFoundFix"));
        putSet(SET, set(KEY, "")).statusCode(200);
        send("PATCH", SET + API, "{\"properties\":{\"encryptionType\":\"EncryptionAtRestWithPlatformAndCustomerKeys\"}}")
            .statusCode(409).body("error.code", equalTo("PropertyChangeNotAllowed"));
        send("PATCH", SET + API, "{\"properties\":{\"activeKey\":{\"keyUrl\":\"not-a-url\"}}}").statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.target", equalTo("diskEncryptionSet.properties.activeKey.keyUrl"));
        send("PATCH", SET + API, "{\"identity\":{\"type\":\"UserAssigned\"}}").statusCode(400)
            .body("error.code", equalTo("FailedIdentityOperation"))
            .body("error.message", equalTo("Identity operation for resource '" + SET + "' failed with error 'Failed "
                + "to perform resource identity operation. Status: 'BadRequest'. Response: '{\"error\":{\"code\":"
                + "\"BadRequest\",\"message\":\"The request format was unexpected : Request requires identities to "
                + "be assigned.\"}}'.'."));
        given().when().get(SET + API).then().statusCode(200)
            .body("identity.type", equalTo("SystemAssigned"))
            .body("properties.activeKey.keyUrl", equalTo(KEY));
    }

    @Test
    void setsAreListedReadAndDeletedAsAzureAnswers() {
        given().when().get(SET + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", equalTo("The Resource 'Microsoft.Compute/diskEncryptionSets/des1' under resource "
                + "group 'rg-des' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix"));
        given().when().get(SETS + API).then().statusCode(200).body("value", empty());
        given().when().delete(SET + API).then().statusCode(204);

        putSet(SET, set(KEY, "")).statusCode(200);
        putSet(SETS + "/des2", set(KEY, "")).statusCode(200);
        given().when().get(SETS + API).then().statusCode(200).body("value.name", containsInAnyOrder("des1", "des2"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.Compute/diskEncryptionSets" + API)
            .then().statusCode(200).body("value.name", containsInAnyOrder("des1", "des2"))
            .body("value[0].properties.provisioningState", equalTo("Succeeded"));

        given().when().delete(SET + API).then().statusCode(200);
        given().when().get(SET + API).then().statusCode(404);
        given().when().delete(SET + API).then().statusCode(204);
    }

    @Test
    void aDiskThatNamesASetTakesItsTypeAndAnswersItsIdAsAzureDoes() {
        putSet(SET, set(KEY, "")).statusCode(200);
        putDisk("d6", namingSet(SET)).statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithCustomerKey"))
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK));
        putDisk("d7", namingSet(SET.toLowerCase())).statusCode(200)
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK));

        putSet(SETS + "/des2", set(KEY, ",\"encryptionType\":\"EncryptionAtRestWithPlatformAndCustomerKeys\""))
            .statusCode(200);
        putDisk("d8", "{\"type\":\"EncryptionAtRestWithPlatformAndCustomerKeys\",\"diskEncryptionSetId\":\""
                + SETS + "/des2\"}").statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithPlatformAndCustomerKeys"))
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK.replace("des1", "des2")));
        given().when().get(DISKS + "/d8" + DISK_API).then().statusCode(200)
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK.replace("des1", "des2")));
        putDisk("d9", namingSet(SETS + "/des2")).statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithPlatformAndCustomerKeys"));
        putDisk("d10", "{\"type\":\"encryptionatrestwithplatformandcustomerkeys\",\"diskEncryptionSetId\":\""
                + SETS + "/des2\"}").statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithPlatformAndCustomerKeys"));

        send("PATCH", DISKS + "/d8" + DISK_API, "{\"properties\":{\"encryption\":{\"type\":"
                + "\"EncryptionAtRestWithPlatformKey\"}}}").statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithPlatformKey"))
            .body("properties.encryption", not(hasKey("diskEncryptionSetId")));
        send("PATCH", DISKS + "/d8" + DISK_API, "{\"properties\":{\"encryption\":" + namingSet(SET) + "}}")
            .statusCode(200)
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithCustomerKey"))
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK));
        send("PATCH", DISKS + "/d8" + DISK_API, "{\"properties\":{\"encryption\":"
                + namingSet(SETS + "/nosuch") + "}}").statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("DiskEncryptionSet '" + SETS + "/nosuch' was not found."));
        given().when().get(DISKS + "/d8" + DISK_API).then().statusCode(200)
            .body("properties.encryption.diskEncryptionSetId", equalTo(SET_IN_DISK));
    }

    @Test
    void aDiskIsRefusedTheSetsAzureRefuses() {
        putSet(SET, set(KEY, "")).statusCode(200);
        putSet(SETS + "/des2", set(KEY, ",\"encryptionType\":\"EncryptionAtRestWithPlatformAndCustomerKeys\""))
            .statusCode(200);

        putDisk("d1", namingSet("garbage")).statusCode(400)
            .body("error.code", equalTo("LinkedInvalidPropertyId"))
            .body("error.message", equalTo("Property id 'garbage' at path 'properties.encryption.diskEncryptionSetId' "
                + "is invalid. Expect fully qualified resource Id that start with '/subscriptions/{subscriptionId}' "
                + "or '/providers/{resourceProviderNamespace}/'."));
        putDisk("d2", "{\"type\":\"EncryptionAtRestWithCustomerKey\"}").statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Resource d2 encrypted with customer managed key has disk encryption set "
                + "missing resource id"));
        putDisk("d3", "{\"type\":\"EncryptionAtRestWithPlatformKey\",\"diskEncryptionSetId\":\"" + SET + "\"}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Resource 'd3' encrypted with platform key has disk encryption set id "
                + "specified."));
        putDisk("d4", namingSet(VAULT)).statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("Id " + VAULT + " is not a valid resource reference."));
        putDisk("d5", namingSet(SETS + "/nosuch")).statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("DiskEncryptionSet '" + SETS + "/nosuch' was not found."));
        send("PUT", DISKS + "/d5" + DISK_API, disk(namingSet(SET)).replace("eastus", "westus2")).statusCode(400)
            .body("error.message", equalTo("DiskEncryptionSet '" + SET + "' was not found."));
        putDisk("d6", "{\"type\":\"EncryptionAtRestWithCustomerKey\",\"diskEncryptionSetId\":\"" + SETS + "/des2\"}")
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("The type of the Disk Encryption Set in the request is "
                + "'EncryptionAtRestWithCustomerKey', but this Disk Encryption Set was created with type "
                + "'EncryptionAtRestWithPlatformAndCustomerKeys'."));

        send("PATCH", SET + API, "{\"identity\":{\"type\":\"None\"}}").statusCode(200);
        String lower = SET.toLowerCase();
        putDisk("d7", namingSet(lower)).statusCode(409)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("Unable to apply encryption using disk encryption set '" + lower + "' "
                + "which has its managed identity disabled. Please update disk encryption set '" + lower + "' by "
                + "enabling system-assigned managed identity on the resource."));

        for (String name : new String[] {"d1", "d2", "d3", "d4", "d5", "d6", "d7"}) {
            given().when().get(DISKS + "/" + name + DISK_API).then().statusCode(404);
        }
    }

    @Test
    void aDiskEncryptionAzureCannotReadIsRefusedBeforeAnySetIsLookedUp() {
        putSet(SET, set(KEY, "")).statusCode(200);
        String typeError = "Error converting value \"Bogus\" to type 'System.Nullable`1[Microsoft.WindowsAzure.DiskRP."
            + "DiskService.API.EncryptionType]'. Path 'properties.encryption.type'.";
        putDisk("b1", "{\"type\":\"Bogus\",\"diskEncryptionSetId\":\"" + SETS + "/nosuch\"}")
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo(typeError))
            .body("error.target", equalTo("diskDescription.properties.encryption.type"));
        putDisk("b2", "{\"type\":\"Bogus\"}")
            .statusCode(400)
            .body("error.message", equalTo(typeError));
        putDisk("b3", "\"platform\"")
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("Error converting value \"platform\" to type "
                + "'Microsoft.WindowsAzure.DiskRP.DiskService.API.Encryption'. Path 'properties.encryption'."))
            .body("error.target", equalTo("diskDescription.properties.encryption"));
        putDisk("b4", "{\"diskEncryptionSetId\":5}")
            .statusCode(400)
            .body("error.code", equalTo("LinkedAuthorizationFailed"))
            .body("error.message", equalTo("The client has permission to perform action 'Microsoft.Compute/disks/write' "
                + "on scope '" + DISKS + "/b4'; however, the linked  property 'properties.encryption.diskEncryptionSetId' "
                + "has values which are of invalid types 'Integer'. The values can only be of type 'String' or Null."));
        putDisk("b5", "{\"diskEncryptionSetId\":{\"id\":\"" + SET + "\"}}")
            .statusCode(400)
            .body("error.code", equalTo("LinkedAuthorizationFailed"))
            .body("error.message", containsString("invalid types 'Object'"));
        String unknown = "/subscriptions/" + UNKNOWN_SUB + "/resourceGroups/rg/providers/Microsoft.Compute/"
            + "diskEncryptionSets/des1";
        putDisk("b6", namingSet(unknown))
            .statusCode(403)
            .body("error.code", equalTo("LinkedAuthorizationFailed"))
            .body("error.message", equalTo("The client has permission to perform action "
                + "'Microsoft.Compute/diskEncryptionSets/read' on scope '" + DISKS + "/b6', however the linked "
                + "subscription '" + UNKNOWN_SUB + "' was not found. "));
        for (String refused : new String[] {"b1", "b2", "b3", "b4", "b5", "b6"}) {
            given().when().get(DISKS + "/" + refused + DISK_API).then().statusCode(404);
        }

        putDisk("p1", "{\"type\":\"encryptionatrestwithplatformkey\"}")
            .statusCode(200)
            .body("properties.encryption", equalTo(Map.of("type", "EncryptionAtRestWithPlatformKey")));
        send("PATCH", DISKS + "/p1" + DISK_API, "{\"properties\":{\"encryption\":{\"type\":\"Bogus\"}}}")
            .statusCode(400)
            .body("error.message", equalTo(typeError))
            .body("error.target", equalTo("diskDescription.properties.encryption.type"));
        send("PATCH", DISKS + "/p1" + DISK_API, "{\"properties\":{\"encryption\":" + namingSet(unknown) + "}}")
            .statusCode(403)
            .body("error.code", equalTo("LinkedAuthorizationFailed"));
        given().when().get(DISKS + "/p1" + DISK_API).then().statusCode(200)
            .body("properties.encryption", equalTo(Map.of("type", "EncryptionAtRestWithPlatformKey")));
    }

    @Test
    void associatedResourcesListsTheDisksThatNameASet() {
        given().when().get(SET + "/associatedResources" + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
        putSet(SET, set(KEY, "")).statusCode(200);
        given().when().get(SET + "/associatedResources" + API).then().statusCode(200).body("value", empty());

        putDisk("d8", namingSet(SET)).statusCode(200);
        putDisk("d6", namingSet(SET)).statusCode(200);
        putDisk("plain", "{\"type\":\"EncryptionAtRestWithPlatformKey\"}").statusCode(200);
        String upper = "/subscriptions/" + SUB + "/resourceGroups/RG-DES/providers/Microsoft.Compute/disks/";
        given().when().get(SET + "/associatedResources" + API).then().statusCode(200)
            .body("value", contains(upper + "D6", upper + "D8"));
    }

    @Test
    void aSetThatADiskNamesIsNotDeleted() {
        putSet(SET, set(KEY, "")).statusCode(200);
        putDisk("d8", namingSet(SET)).statusCode(200);
        putDisk("d6", namingSet(SET)).statusCode(200);

        given().when().delete(SET + API).then().statusCode(409)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("DiskEncryptionSet 'des1' is being used by resource 'd6' and cannot be "
                + "deleted."));
        given().when().get(SET + API).then().statusCode(200);

        given().when().delete(DISKS + "/d6" + DISK_API).then().statusCode(200);
        send("PATCH", DISKS + "/d8" + DISK_API, "{\"properties\":{\"encryption\":{\"type\":"
            + "\"EncryptionAtRestWithPlatformKey\"}}}").statusCode(200);
        given().when().delete(SET + API).then().statusCode(200);
        given().when().get(SET + API).then().statusCode(404);
    }
}
