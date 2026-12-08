package io.floci.az.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * {@link StrictStorageAccessProfile} with {@code AzureChinaCloud} as the default cloud, for the tests that check a
 * storage request is judged in the cloud its host names rather than the default one. Shared by the Blob, Queue and
 * Table sovereign cloud test classes, so the three boot one application.
 */
public class StrictStorageAccessChinaCloudProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-az.parity-overrides.strict-storage-access", "true",
                "floci-az.cloud.default", "AzureChinaCloud");
    }
}
