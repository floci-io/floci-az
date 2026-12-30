package io.floci.az.core.storage;

import io.floci.az.config.EmulatorConfig;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Proves that a per-service storage override actually reaches the backend.
 *
 * <p>This is the test that fails when a service is missing its case in
 * {@code StorageFactory.serviceConfig}. Asserting the backend type under the default
 * configuration cannot catch that: {@code resolveMode} falls back to the global mode, so an
 * unwired service and a correctly wired one both yield the global backend and every assertion
 * passes either way. The override has to differ from the global mode for the wiring to be
 * observable at all, which is why this class carries a profile and
 * {@link StorageLadderWiringTest} does not.
 */
@QuarkusTest
@TestProfile(StorageLadderOverrideTest.EmailPersistentProfile.class)
@DisplayName("StorageFactory — a per-service mode override overrides only that service")
public class StorageLadderOverrideTest {

    /**
     * Email, search, IoT Hub, Cosmos DB and Data Factory are pinned to {@code persistent} while the global mode stays {@code memory}.
     * {@code persistent-path} is redirected to the build directory because the shipped default
     * is {@code ./data}, which would write into the working tree during a test run.
     */
    public static class EmailPersistentProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                "floci-az.storage.mode", "memory",
                "floci-az.storage.services.email.mode", "persistent",
                "floci-az.storage.services.search.mode", "persistent",
                "floci-az.storage.services.iothub.mode", "persistent",
                "floci-az.storage.services.cosmos.mode", "persistent",
                "floci-az.storage.services.data-factory.mode", "persistent",
                "floci-az.storage.services.recovery-services.mode", "persistent",
                "floci-az.storage.persistent-path", Path.of("target", "storage-ladder-test").toString());
        }
    }

    @Inject
    StorageFactory storageFactory;

    @Inject
    EmulatorConfig config;

    @Test
    @DisplayName("email follows its own mode, not the global one")
    void emailOverrideTakesEffect() {
        assertEquals("memory", config.storage().mode(), "the global mode must differ for this test to prove anything");
        assertEquals(PersistentStorage.class, storageFactory.create("email").getClass());
    }

    @Test
    @DisplayName("search follows its own mode, not the global one")
    void searchOverrideTakesEffect() {
        assertEquals(PersistentStorage.class, storageFactory.create("search").getClass());
    }

    @Test
    @DisplayName("iothub follows its own mode, not the global one")
    void iotHubOverrideTakesEffect() {
        assertEquals(PersistentStorage.class, storageFactory.create("iothub").getClass());
    }

    @Test
    @DisplayName("datafactory follows its own mode, not the global one")
    void dataFactoryOverrideTakesEffect() {
        assertEquals(PersistentStorage.class, storageFactory.create("datafactory").getClass());
    }

    @Test
    @DisplayName("recoveryservices follows its own mode, not the global one")
    void recoveryServicesOverrideTakesEffect() {
        assertEquals(PersistentStorage.class, storageFactory.create("recoveryservices").getClass());
    }

    @Test
    @DisplayName("the Cosmos DB management plane follows the cosmos mode, not the global one")
    void cosmosOverrideCoversItsManagementPlane() {
        assertEquals(PersistentStorage.class, storageFactory.create("cosmos").getClass());
        assertEquals(PersistentStorage.class, storageFactory.create("cosmos-arm").getClass());
    }

    @Test
    @DisplayName("the override does not leak into other services")
    void otherServicesKeepTheGlobalMode() {
        assertEquals(InMemoryStorage.class, storageFactory.create("queue").getClass());
        assertEquals(InMemoryStorage.class, storageFactory.create("blob").getClass());
    }
}
