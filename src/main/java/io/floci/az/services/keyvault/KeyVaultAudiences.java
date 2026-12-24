package io.floci.az.services.keyvault;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;

import java.util.Optional;

/**
 * The resource a Key Vault or Managed HSM data plane names in its Bearer challenge, and the one token audience it
 * accepts under {@code parity-overrides.strict-keyvault-access}: {@code https://vault.azure.net} or
 * {@code https://managedhsm.azure.net} in the public cloud, and each sovereign cloud's own suffix elsewhere. One
 * function feeds both, so the challenge never asks the SDK for a token the gate then refuses.
 */
public final class KeyVaultAudiences {

    private KeyVaultAudiences() {
    }

    /**
     * {@code https://} plus the cloud's Key Vault (or Managed HSM) suffix, or the public cloud's when {@code cloud}
     * leaves that suffix unsettled.
     */
    public static String resource(CloudProfile cloud, boolean hsm) {
        CloudSuffix service = hsm ? CloudSuffix.MHSM : CloudSuffix.KEYVAULT;
        Optional<String> suffix = cloud.suffix(service);
        if (suffix.isPresent()) {
            return "https://" + suffix.get();
        }
        return "https://" + CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD).suffix(service).orElseThrow();
    }

    /** Whether {@code audience} is {@link #resource}, ignoring case and one trailing slash. */
    public static boolean accepts(CloudProfile cloud, boolean hsm, String audience) {
        if (audience == null) {
            return false;
        }
        String wanted = audience.endsWith("/") ? audience.substring(0, audience.length() - 1) : audience;
        return resource(cloud, hsm).equalsIgnoreCase(wanted);
    }

    /** The cloud the routing filter resolved for {@code request}, or {@code defaultCloud} when it resolved none. */
    public static CloudProfile cloudOf(AzureRequest request, String defaultCloud) {
        if (request.scope() == null) {
            return CloudCatalog.forNameOrPublic(defaultCloud);
        }
        return request.scope().cloud();
    }
}
