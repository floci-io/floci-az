package io.floci.az.services.recoveryservices;

import io.floci.az.core.StoredObject;
import io.floci.az.core.storage.StorageLadderOverrideTest;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.BackupPolicy;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.ProtectedItem;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.Vault;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.PersistentStorage;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In persistent mode a vault and its policies are written through to {@code recoveryservices.json}. A fresh backend
 * over the same file reads what a restarted emulator would.
 */
@QuarkusTest
// Shares StorageLadderOverrideTest's profile, which pins Recovery Services to persistent mode: one app start for both.
@TestProfile(StorageLadderOverrideTest.EmailPersistentProfile.class)
@DisplayName("Recovery Services: a vault, its policies and its machines survive a restart in persistent mode")
class RecoveryServicesPersistenceTest {

    private static final Path FILE = Path.of("target", "storage-ladder-test", "recoveryservices.json");
    private static final String VAULT = "/subscriptions/b3000000-0000-4000-8000-000000000004/resourceGroups/rg"
        + "/providers/Microsoft.RecoveryServices/vaults/persisted-rsv";
    private static final String API = "?api-version=2025-08-01";

    @Test
    void theStoredVaultAndItsPoliciesAreWhatWasAnswered() throws Exception {
        // The file outlives the run, so start from an empty one.
        given().post("/_floci/state/reset").then().statusCode(200);
        put(VAULT, "{\"location\": \"eastus2\", \"tags\": {\"env\": \"dev\"}, \"sku\": {\"name\": \"Standard\"}, "
            + "\"identity\": {\"type\": \"SystemAssigned\"}, \"properties\": {\"publicNetworkAccess\": \"Disabled\"}}",
            201);
        put(VAULT + "/replicationVaultSettings/default",
            "{\"properties\": {\"vmwareToAzureProviderType\": \"Vmware\"}}", 200);
        Map<String, Object> vault = given().when().get(VAULT + API).then().extract().path("$");
        String machine = "/subscriptions/b3000000-0000-4000-8000-000000000004/resourceGroups/rg/providers/"
            + "Microsoft.Compute/virtualMachines/vm1";
        given().contentType("application/json").body("{\"location\": \"eastus2\", \"properties\": {}}")
            .when().put(machine + "?api-version=2024-11-01").then().statusCode(201);
        put(VAULT + "/backupFabrics/Azure/protectionContainers/iaasvmcontainer;iaasvmcontainerv2;rg;vm1/protectedItems/"
            + "vm;iaasvmcontainerv2;rg;vm1", "{\"properties\": {\"protectedItemType\": "
            + "\"Microsoft.Compute/virtualMachines\", \"policyId\": \"" + VAULT + "/backupPolicies/DefaultPolicy\", "
            + "\"sourceResourceId\": \"" + machine + "\", \"extendedProperties\": {\"diskExclusionProperties\": "
            + "{\"diskLunList\": [], \"isInclusionList\": true}}}}", 202);
        Map<String, Object> policy = given().when().get(VAULT + "/backupPolicies/EnhancedPolicy" + API)
            .then().extract().path("$");

        PersistentStorage<String, StoredObject> reloaded =
            new PersistentStorage<>(FILE, new TypeReference<Map<String, StoredObject>>() { });
        reloaded.load();

        Vault stored = read(reloaded, "/vaults/persisted-rsv", Vault.class);
        assertEquals(vault, stored.toArm("2025-08-01"));
        assertEquals("Vmware", stored.vmwareProvider());
        assertEquals(policy, read(reloaded, "/backuppolicies/enhancedpolicy", BackupPolicy.class).toArm(0));
        ProtectedItem item = read(reloaded, "/protecteditems/vm;iaasvmcontainerv2;rg;vm1", ProtectedItem.class);
        assertEquals(machine, item.vmId());
        assertEquals("DefaultPolicy", item.policyName());
        assertEquals(Map.of("diskExclusionProperties", Map.of("diskLunList", List.of(), "isInclusionList", true)),
            item.extendedProperties());
    }

    private static void put(String id, String body, int status) {
        given().contentType("application/json").body(body).when().put(id + API).then().statusCode(status);
    }

    private static <T> T read(PersistentStorage<String, StoredObject> storage, String suffix, Class<T> type)
            throws Exception {
        List<StoredObject> found = storage.scan(key -> key.endsWith(suffix));
        assertEquals(1, found.size(), suffix);
        return CoreJackson.jsonMapper().readValue(found.getFirst().data(), type);
    }
}
