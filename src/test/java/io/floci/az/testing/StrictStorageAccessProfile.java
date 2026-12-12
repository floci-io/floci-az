package io.floci.az.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Turns on {@code floci-az.parity-overrides.strict-storage-access}, so every Blob, Queue and Table request needs a
 * credential the account's keys or the emulator's Entra signed, with every other setting at its default.
 *
 * <p>Shared by the strict Blob, Queue and Table test classes: Quarkus builds one application per distinct profile
 * class, so one profile here saves a boot per class that would otherwise declare its own (see
 * {@link StrictNamesProfile}).
 */
public class StrictStorageAccessProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-az.parity-overrides.strict-storage-access", "true");
    }
}
