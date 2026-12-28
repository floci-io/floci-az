package io.floci.az.services.datafactory;

import io.floci.az.core.StoredObject;
import io.floci.az.core.storage.StorageLadderOverrideTest;
import io.floci.az.services.datafactory.DataFactoryModels.Factory;
import io.floci.az.services.datafactory.DataFactoryModels.IntegrationRuntime;
import io.floci.az.services.datafactory.DataFactoryModels.ManagedVirtualNetwork;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In persistent mode a factory and what it holds are written through to {@code datafactory.json}. A fresh backend over
 * the same file reads what a restarted emulator would.
 */
@QuarkusTest
// Shares StorageLadderOverrideTest's profile, which pins Data Factory to persistent mode: one app start for both.
@TestProfile(StorageLadderOverrideTest.EmailPersistentProfile.class)
@DisplayName("Data Factory: a factory, its runtime and its keys survive a restart in persistent mode")
class DataFactoryPersistenceTest {

    private static final Path FILE = Path.of("target", "storage-ladder-test", "datafactory.json");
    private static final String FACTORY = "/subscriptions/df000000-0000-4000-8000-000000000004/resourceGroups/rg"
        + "/providers/Microsoft.DataFactory/factories/persisted-adf";
    private static final String API = "?api-version=2018-06-01";

    @Test
    void theStoredFactoryAndItsChildrenAreWhatWasAnswered() throws Exception {
        // The file outlives the run, so start from an empty one.
        given().post("/_floci/state/reset").then().statusCode(200);
        put(FACTORY, "{\"location\": \"eastus2\", \"tags\": {\"env\": \"dev\"}, "
            + "\"identity\": {\"type\": \"SystemAssigned\"}, \"properties\": {\"publicNetworkAccess\": \"Disabled\"}}");
        put(FACTORY + "/managedVirtualNetworks/default", "{\"properties\": {}}");
        put(FACTORY + "/integrationRuntimes/ir1", "{\"properties\": {\"type\": \"SelfHosted\"}}");
        Map<String, Object> factory = given().when().get(FACTORY + API).then().extract().path("$");
        String vNetId = given().when().get(FACTORY + "/managedVirtualNetworks/default" + API)
            .then().extract().path("properties.vNetId");
        String authKey = given().when().post(FACTORY + "/integrationRuntimes/ir1/listAuthKeys" + API)
            .then().extract().path("authKey1");

        PersistentStorage<String, StoredObject> reloaded =
            new PersistentStorage<>(FILE, new TypeReference<Map<String, StoredObject>>() { });
        reloaded.load();

        Factory storedFactory = read(reloaded, "/factories/persisted-adf", Factory.class);
        assertEquals(factory.get("eTag"), storedFactory.toArm().get("eTag"));
        assertEquals(factory.get("identity"), storedFactory.identity());
        assertEquals(Map.of("env", "dev"), storedFactory.tags());
        assertEquals(Map.of("publicNetworkAccess", "Disabled"), storedFactory.properties());
        assertEquals(vNetId,
            read(reloaded, "/managedvirtualnetworks/default", ManagedVirtualNetwork.class).vNetId());
        IntegrationRuntime runtime = read(reloaded, "/integrationruntimes/ir1", IntegrationRuntime.class);
        assertEquals("SelfHosted", runtime.type());
        assertTrue(authKey.contains(runtime.keyId()) && authKey.endsWith("@" + runtime.authKey1()));
    }

    private static void put(String id, String body) {
        given().contentType("application/json").body(body).when().put(id + API).then().statusCode(200);
    }

    private static <T> T read(PersistentStorage<String, StoredObject> storage, String suffix, Class<T> type)
            throws Exception {
        List<StoredObject> found = storage.scan(key -> key.endsWith(suffix));
        assertEquals(1, found.size(), suffix);
        return CoreJackson.jsonMapper().readValue(found.getFirst().data(), type);
    }
}
