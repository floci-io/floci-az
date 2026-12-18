package io.floci.az.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Turns on {@code floci-az.parity-overrides.strict-keyvault-access}, so every Key Vault and Managed HSM data-plane
 * request needs a Bearer token the emulator's Entra signed for the vault's resource and tenant. It also registers a
 * second tenant, {@link #OTHER_TENANT}, whose tokens the gate must refuse.
 */
public class StrictKeyVaultAccessProfile implements QuarkusTestProfile {

    /** A tenant that is not the one any vault in the tests belongs to. */
    public static final String OTHER_TENANT = "77777777-0000-0000-0000-000000000000";

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-az.parity-overrides.strict-keyvault-access", "true",
                "floci-az.tenants[0].id", OTHER_TENANT,
                "floci-az.tenants[0].display-name", "Other tenant",
                "floci-az.tenants[0].default-domain", "other.example");
    }
}
