package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * {@code Microsoft.Compute/disks} at 2023-04-02, the version azurerm uses, as {@link VmDisks} serves it, and the VM
 * writes and reads azurerm's data disk attachment makes. The expected bodies are the ones Azure answered for the same
 * requests.
 */
@QuarkusTest
class VmDisksTest {

    private static final String SUB = "sub-vmdisk";
    private static final String RG = "rg-vmdisk";
    private static final String API = "?api-version=2023-04-02";
    private static final String VM_API = "?api-version=2024-03-01";
    private static final String GROUP = "/subscriptions/" + SUB + "/resourceGroups/" + RG;
    private static final String DISKS = GROUP + "/providers/Microsoft.Compute/disks";
    private static final String DISK = DISKS + "/data1";
    private static final String VM = GROUP + "/providers/Microsoft.Compute/virtualMachines/vm1";

    private static final String EMPTY_DISK = """
        {"location": "eastus", "sku": {"name": "Standard_LRS"},
         "properties": {"creationData": {"createOption": "Empty"}, "diskSizeGB": 4}}
        """;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void putDisk(String disk, String body, int status) {
        given().contentType(ContentType.JSON).body(body).when().put(disk + API).then().statusCode(status);
    }

    private static void putVm(List<Map<String, Object>> dataDisks, int status) {
        given().contentType(ContentType.JSON).body(vmBody(dataDisks)).when().put(VM + VM_API).then().statusCode(status);
    }

    private static Map<String, Object> vmBody(List<Map<String, Object>> dataDisks) {
        return Map.of("location", "eastus", "properties", Map.of(
            "hardwareProfile", Map.of("vmSize", "Standard_B1s"),
            "storageProfile", Map.of(
                "osDisk", Map.of("name", "vm1-os", "createOption", "FromImage",
                    "managedDisk", Map.of("storageAccountType", "Standard_LRS")),
                "dataDisks", dataDisks)));
    }

    /** The data disk azurerm's attachment appends to the VM it read. */
    private static Map<String, Object> attached(String name, String id) {
        return Map.of("name", name, "lun", 0, "caching", "ReadWrite", "createOption", "Attach",
            "writeAcceleratorEnabled", false, "managedDisk", Map.of("id", id, "storageAccountType", "Standard_LRS"));
    }

    @Test
    void anEmptyDiskIsAnsweredAsAzureFillsItIn() {
        given().contentType(ContentType.JSON).body(EMPTY_DISK)
            .when().put(DISK + API)
            .then().statusCode(200)
            .body("id", equalTo(DISK))
            .body("name", equalTo("data1"))
            .body("type", equalTo("Microsoft.Compute/disks"))
            .body("location", equalTo("eastus"))
            .body("sku.name", equalTo("Standard_LRS"))
            .body("sku.tier", equalTo("Standard"))
            .body("$", not(hasKey("managedBy")))
            .body("properties.creationData.createOption", equalTo("Empty"))
            .body("properties.diskSizeGB", equalTo(4))
            .body("properties.diskSizeBytes", equalTo(4294967296L))
            .body("properties.encryption.type", equalTo("EncryptionAtRestWithPlatformKey"))
            .body("properties.networkAccessPolicy", equalTo("AllowAll"))
            .body("properties.publicNetworkAccess", equalTo("Enabled"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.diskState", equalTo("Unattached"))
            .body("properties.uniqueId", matchesPattern("[0-9a-f-]{36}"))
            .body("properties.timeCreated", notNullValue())
            .body("keySet().findAll { it.startsWith('_') }", empty());

        given().when().get(DISK + API)
            .then().statusCode(200)
            .body("properties.diskState", equalTo("Unattached"))
            .body("properties.provisioningState", equalTo("Succeeded"));
    }

    @Test
    void aDiskSentWithNoSkuIsStandardLrs() {
        putDisk(DISK, """
            {"location": "eastus", "properties": {"creationData": {"createOption": "Empty"}, "diskSizeGB": 4}}
            """, 200);
        given().when().get(DISK + API)
            .then().statusCode(200).body("sku.name", equalTo("Standard_LRS")).body("sku.tier", equalTo("Standard"));
    }

    @Test
    void theSkuTierIsTheOneAzureAnswersAndIsLeftOutWhereNoneWasSeen() {
        Map<String, String> tiers = Map.of("Premium_LRS", "Premium", "Premium_ZRS", "Premium",
            "StandardSSD_LRS", "Standard", "StandardSSD_ZRS", "Standard");
        tiers.forEach((sku, tier) -> given().contentType(ContentType.JSON)
            .body(EMPTY_DISK.replace("Standard_LRS", sku))
            .when().put(DISKS + "/" + sku.toLowerCase().replace("_", "") + API)
            .then().statusCode(200).body("sku.name", equalTo(sku)).body("sku.tier", equalTo(tier)));
        given().contentType(ContentType.JSON).body(EMPTY_DISK.replace("Standard_LRS", "UltraSSD_LRS"))
            .when().put(DISKS + "/ultra" + API)
            .then().statusCode(200).body("sku.name", equalTo("UltraSSD_LRS")).body("sku", not(hasKey("tier")));
    }

    @Test
    void aSkuAzureDoesNotOfferForDisksIsRefused() {
        given().contentType(ContentType.JSON).body(EMPTY_DISK.replace("Standard_LRS", "Fast_LRS"))
            .when().put(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.target", equalTo("sku"))
            .body("error.message", startsWith("SKU Fast_LRS is not supported for resource type Disk in this region."));
        putDisk(DISK, EMPTY_DISK, 200);
        given().contentType(ContentType.JSON).body("{\"sku\":{\"name\":\"Fast_LRS\"}}")
            .when().patch(DISK + API)
            .then().statusCode(400).body("error.target", equalTo("sku"));
        given().when().get(DISK + API).then().body("sku.name", equalTo("Standard_LRS"));
    }

    @Test
    void aDiskWithNoCreationDataOrCreateOptionIsRefused() {
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard_LRS\"},\"properties\":{\"diskSizeGB\":4}}")
            .when().put(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Required parameter 'creationData' is missing (null)."))
            .body("error.target", equalTo("creationData"));
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"creationData\":{},\"diskSizeGB\":4}}")
            .when().put(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("The value of parameter creationData is invalid."))
            .body("error.target", equalTo("creationData"));
        given().when().get(DISK + API).then().statusCode(404);
    }

    @Test
    void anEmptyDiskNeedsASizeButACopyDoesNot() {
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"creationData\":{\"createOption\":\"Empty\"}}}")
            .when().put(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Required parameter 'disk.diskSizeGb' is missing (null)."))
            .body("error.target", equalTo("disk.diskSizeGb"));
        putDisk(DISK, EMPTY_DISK, 200);
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"creationData\":{\"createOption\":\"Copy\","
                + "\"sourceResourceId\":\"" + DISK + "\"}}}")
            .when().put(DISKS + "/copy" + API)
            .then().statusCode(200)
            .body("properties", not(hasKey("diskSizeGB")))
            .body("properties", not(hasKey("diskSizeBytes")));
    }

    @Test
    void aDiskWithNoLocationIsRefused() {
        given().contentType(ContentType.JSON)
            .body("{\"properties\":{\"creationData\":{\"createOption\":\"Empty\"},\"diskSizeGB\":4}}")
            .when().put(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("LocationRequired"))
            .body("error.message", equalTo("The location property is required for this definition."));
    }

    @Test
    void aSecondPutReplacesTheDiskButKeepsItsIdentity() {
        JsonPath first = given().contentType(ContentType.JSON).body(EMPTY_DISK)
            .when().put(DISK + API).then().statusCode(200).extract().jsonPath();
        given().contentType(ContentType.JSON)
            .body(EMPTY_DISK.replace("\"location\": \"eastus\",", "\"location\": \"eastus\", \"tags\": {\"k\": \"v\"},")
                .replace("\"diskSizeGB\": 4", "\"diskSizeGB\": 8, \"uniqueId\": \"sent\", \"timeCreated\": \"sent\""))
            .when().put(DISK + API)
            .then().statusCode(200)
            .body("tags.k", equalTo("v"))
            .body("properties.diskSizeGB", equalTo(8))
            .body("properties.uniqueId", equalTo(first.getString("properties.uniqueId")))
            .body("properties.timeCreated", equalTo(first.getString("properties.timeCreated")));
    }

    @Test
    void theReadOnlyMembersAClientSendsBackAreNotKept() {
        given().contentType(ContentType.JSON)
            .body(EMPTY_DISK.replace("\"diskSizeGB\": 4", "\"diskSizeGB\": 4, "
                + "\"LastOwnershipUpdateTime\": \"sent\", \"propertyUpdatesInProgress\": {\"targetTier\": \"P30\"}, "
                + "\"shareInfo\": [], \"burstingEnabledTime\": \"sent\""))
            .when().put(DISK + API)
            .then().statusCode(200)
            .body("properties", not(hasKey("LastOwnershipUpdateTime")))
            .body("properties", not(hasKey("propertyUpdatesInProgress")))
            .body("properties", not(hasKey("shareInfo")))
            .body("properties", not(hasKey("burstingEnabledTime")));
        given().contentType(ContentType.JSON).body("{\"properties\":{\"LastOwnershipUpdateTime\":\"sent\"}}")
            .when().patch(DISK + API)
            .then().statusCode(200)
            .body("properties", not(hasKey("LastOwnershipUpdateTime")));
    }

    @Test
    void aDiskCanGrowButNotShrink() {
        putDisk(DISK, EMPTY_DISK, 200);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"diskSizeGB\":8},\"tags\":{\"env\":\"probe\"}}")
            .when().patch(DISK + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("probe"))
            .body("properties.diskSizeGB", equalTo(8))
            .body("properties.diskSizeBytes", equalTo(8589934592L))
            .body("properties.creationData.createOption", equalTo("Empty"));

        given().contentType(ContentType.JSON).body("{\"properties\":{\"diskSizeGB\":4}}")
            .when().patch(DISK + API)
            .then().statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", startsWith("The disk/snapshot resource with id " + DISK + " cannot be resized down."));
        given().contentType(ContentType.JSON).body(EMPTY_DISK)
            .when().put(DISK + API)
            .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        given().when().get(DISK + API).then().body("properties.diskSizeGB", equalTo(8));
    }

    @Test
    void aPatchChangesTheSkuAndRemovesAMemberSentAsNull() {
        putDisk(DISK, EMPTY_DISK.replace("\"diskSizeGB\": 4", "\"diskSizeGB\": 4, \"burstingEnabled\": true"), 200);
        given().contentType(ContentType.JSON)
            .body("{\"sku\":{\"name\":\"StandardSSD_LRS\"},\"properties\":{\"burstingEnabled\":null}}")
            .when().patch(DISK + API)
            .then().statusCode(200)
            .body("sku.name", equalTo("StandardSSD_LRS"))
            .body("sku.tier", equalTo("Standard"))
            .body("properties", not(hasKey("burstingEnabled")))
            .body("properties.diskSizeGB", equalTo(4));
    }

    @Test
    void aMissingDiskIsNotFound() {
        given().when().get(DISK + API)
            .then().statusCode(404)
            .body("error.code", equalTo("NotFound"))
            .body("error.message", equalTo("Disk data1 is not found."));
        given().contentType(ContentType.JSON).body("{\"tags\":{\"k\":\"v\"}}")
            .when().patch(DISK + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", startsWith("The Resource 'Microsoft.Compute/disks/data1' under resource group '"
                + RG + "' was not found."));
    }

    @Test
    void aDeleteAnswers200ThenTheDiskIsGoneAndASecondDeleteAnswers204() {
        putDisk(DISK, EMPTY_DISK, 200);
        given().when().delete(DISK + API).then().statusCode(200);
        given().when().get(DISK + API).then().statusCode(404);
        given().when().delete(DISK + API).then().statusCode(204);
    }

    @Test
    void disksAreListedByResourceGroupAndBySubscription() {
        putDisk(DISK, EMPTY_DISK, 200);
        putDisk("/subscriptions/" + SUB + "/resourceGroups/rg-other/providers/Microsoft.Compute/disks/data2",
            EMPTY_DISK, 200);
        given().when().get(DISKS + API)
            .then().statusCode(200)
            .body("value.name", contains("data1"))
            .body("value[0].properties.diskState", equalTo("Unattached"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.Compute/disks" + API)
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("data1", "data2"));
    }

    @Test
    void anAttachedDiskIsManagedByItsVmAndTheVmAnswersTheDataDiskAsAzureDoes() {
        putDisk(DISK, EMPTY_DISK, 200);
        putVm(List.of(), 201);
        putVm(List.of(attached("data1", DISK)), 200);

        given().when().get(VM + VM_API)
            .then().statusCode(200)
            .body("properties.storageProfile.dataDisks", hasSize(1))
            .body("properties.storageProfile.dataDisks[0].name", equalTo("data1"))
            .body("properties.storageProfile.dataDisks[0].lun", equalTo(0))
            .body("properties.storageProfile.dataDisks[0].caching", equalTo("ReadWrite"))
            .body("properties.storageProfile.dataDisks[0].createOption", equalTo("Attach"))
            .body("properties.storageProfile.dataDisks[0].writeAcceleratorEnabled", equalTo(false))
            .body("properties.storageProfile.dataDisks[0].managedDisk.id", equalTo(DISK))
            .body("properties.storageProfile.dataDisks[0].managedDisk.storageAccountType", equalTo("Standard_LRS"))
            .body("properties.storageProfile.dataDisks[0].deleteOption", equalTo("Detach"))
            .body("properties.storageProfile.dataDisks[0].diskSizeGB", equalTo(4))
            .body("properties.storageProfile.dataDisks[0].toBeDetached", equalTo(false));

        given().when().get(DISK + API)
            .then().statusCode(200)
            .body("managedBy", equalTo(VM))
            .body("properties.diskState", equalTo("Attached"));
        given().when().get(DISKS + API).then().body("value[0].managedBy", equalTo(VM));
    }

    @Test
    void theVmAnswersTheDisksCurrentSizeAndKeepsADeleteOptionItSet() {
        putDisk(DISK, EMPTY_DISK, 200);
        Map<String, Object> dataDisk = new LinkedHashMap<>(attached("data1", DISK));
        dataDisk.put("deleteOption", "Delete");
        putVm(List.of(dataDisk), 201);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"diskSizeGB\":16}}")
            .when().patch(DISK + API).then().statusCode(200);
        given().when().get(VM + VM_API)
            .then().statusCode(200)
            .body("properties.storageProfile.dataDisks[0].diskSizeGB", equalTo(16))
            .body("properties.storageProfile.dataDisks[0].deleteOption", equalTo("Delete"));
    }

    @Test
    void aDiskIdInAnotherCasingStillCountsAsAttached() {
        putDisk(DISK, EMPTY_DISK, 200);
        putVm(List.of(attached("data1", DISK.toLowerCase())), 201);
        given().when().get(DISK + API).then().body("managedBy", equalTo(VM));
        given().when().delete(DISK + API).then().statusCode(409);
    }

    @Test
    void anAttachedDiskCannotBeDeletedUntilItIsDetached() {
        putDisk(DISK, EMPTY_DISK, 200);
        putVm(List.of(attached("data1", DISK)), 201);

        given().when().delete(DISK + API)
            .then().statusCode(409)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("Disk data1 is attached to VM " + VM + "."));
        given().when().get(DISK + API).then().statusCode(200);

        putVm(List.of(), 200);
        given().when().get(DISK + API)
            .then().statusCode(200)
            .body("$", not(hasKey("managedBy")))
            .body("properties.diskState", equalTo("Unattached"));
        given().when().delete(DISK + API).then().statusCode(200);
    }

    @Test
    void deletingTheVmLeavesItsDataDiskUnattached() {
        putDisk(DISK, EMPTY_DISK, 200);
        putVm(List.of(attached("data1", DISK)), 201);
        given().when().delete(VM + VM_API).then().statusCode(204);
        given().when().get(DISK + API)
            .then().statusCode(200)
            .body("$", not(hasKey("managedBy")))
            .body("properties.diskState", equalTo("Unattached"));
    }

    @Test
    void attachingADiskThatDoesNotExistIsRefusedAndLeavesTheVmAsItWas() {
        putVm(List.of(), 201);
        String missing = DISKS + "/missing";
        given().contentType(ContentType.JSON).body(vmBody(List.of(attached("missing", missing))))
            .when().put(VM + VM_API)
            .then().statusCode(404)
            .body("error.code", equalTo("NotFound"))
            .body("error.message", equalTo("Disk missing is not found."))
            .body("error.target", equalTo(missing));
        given().when().get(VM + VM_API).then().statusCode(200).body("properties.storageProfile.dataDisks", empty());

        given().contentType(ContentType.JSON).body(vmBody(List.of(attached("missing", missing))))
            .when().put(GROUP + "/providers/Microsoft.Compute/virtualMachines/vm2" + VM_API)
            .then().statusCode(404);
        given().when().get(GROUP + "/providers/Microsoft.Compute/virtualMachines/vm2" + VM_API).then().statusCode(404);
    }

    @Test
    void aDataDiskTheVmCreatesIsNotCheckedAgainstTheDisks() {
        putVm(List.of(Map.of("name", "scratch", "lun", 1, "createOption", "Empty", "diskSizeGB", 32)), 201);
        given().when().get(VM + VM_API)
            .then().statusCode(200)
            .body("properties.storageProfile.dataDisks[0].diskSizeGB", equalTo(32))
            .body("properties.storageProfile.dataDisks[0].deleteOption", equalTo("Detach"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theAttachmentRoundTripKeepsTheDataDiskList() {
        putDisk(DISK, EMPTY_DISK, 200);
        putDisk(DISKS + "/data2", EMPTY_DISK, 200);
        putVm(List.of(attached("data1", DISK)), 201);

        // azurerm's second attachment: the VM as read, with one more data disk, PUT back whole.
        Map<String, Object> read = given().when().get(VM + VM_API).then().statusCode(200).extract().as(Map.class);
        Map<String, Object> properties = (Map<String, Object>) read.get("properties");
        Map<String, Object> profile = (Map<String, Object>) properties.get("storageProfile");
        List<Object> dataDisks = new ArrayList<>((List<Object>) profile.get("dataDisks"));
        Map<String, Object> second = new LinkedHashMap<>(attached("data2", DISKS + "/data2"));
        second.put("lun", 1);
        dataDisks.add(second);
        profile.put("dataDisks", dataDisks);
        given().contentType(ContentType.JSON).body(read).when().put(VM + VM_API).then().statusCode(200);

        List<Map<String, Object>> after = given().when().get(VM + VM_API).then().statusCode(200)
            .extract().jsonPath().getList("properties.storageProfile.dataDisks");
        assertThat(after, hasSize(2));
        assertThat(after.get(0).get("name"), equalTo("data1"));
        assertThat(after.get(1).get("name"), equalTo("data2"));
        assertThat(after.get(1).get("lun"), equalTo(1));
        given().when().get(DISKS + "/data2" + API).then().body("managedBy", equalTo(VM));
    }
}
