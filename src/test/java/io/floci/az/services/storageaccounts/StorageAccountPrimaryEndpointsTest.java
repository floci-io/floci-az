package io.floci.az.services.storageaccounts;

import io.floci.az.core.arm.ArmJson;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StorageAccountPrimaryEndpointsTest {

    private static final String ACCOUNT_ID =
            "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-test"
                    + "/providers/Microsoft.Storage/storageAccounts/flocitestsa";

    @Test
    void primaryEndpointsUseHttpWhenTlsIsDisabled() {
        Map<String, Object> doc = StorageAccountArmService.document(
                ACCOUNT_ID, "flocitestsa", Map.of("location", "eastus"), Map.of(), false, "eastus", false);

        Map<String, Object> properties = ArmJson.cast(doc.get("properties"));
        Map<String, Object> endpoints = ArmJson.cast(properties.get("primaryEndpoints"));

        assertEquals("http://flocitestsa.blob.core.windows.net/", endpoints.get("blob"));
        assertEquals("http://flocitestsa.dfs.core.windows.net/", endpoints.get("dfs"));
        assertEquals("http://flocitestsa.queue.core.windows.net/", endpoints.get("queue"));
        assertEquals("http://flocitestsa.table.core.windows.net/", endpoints.get("table"));
    }

    @Test
    void primaryEndpointsUseHttpsWhenTlsIsEnabled() {
        Map<String, Object> doc = StorageAccountArmService.document(
                ACCOUNT_ID, "flocitestsa", Map.of("location", "eastus"), Map.of(), false, "eastus", true);

        Map<String, Object> properties = ArmJson.cast(doc.get("properties"));
        Map<String, Object> endpoints = ArmJson.cast(properties.get("primaryEndpoints"));

        assertEquals("https://flocitestsa.blob.core.windows.net/", endpoints.get("blob"));
        assertEquals("https://flocitestsa.dfs.core.windows.net/", endpoints.get("dfs"));
        assertEquals("https://flocitestsa.queue.core.windows.net/", endpoints.get("queue"));
        assertEquals("https://flocitestsa.table.core.windows.net/", endpoints.get("table"));
    }
}
