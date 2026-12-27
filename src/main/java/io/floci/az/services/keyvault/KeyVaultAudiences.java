package io.floci.az.services.keyvault;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;

import java.util.Locale;
import java.util.Optional;

/**
 * The resource a Key Vault or Managed HSM data plane names in its Bearer challenge, and the token audiences it
 * accepts under {@code parity-overrides.strict-keyvault-access}: {@code https://vault.azure.net} or
 * {@code https://managedhsm.azure.net} in the public cloud, and each sovereign cloud's own suffix elsewhere. A vault
 * called on an emulator host, such as {@code kv.vault.localhost:4577}, names the parent of that host instead,
 * {@code https://vault.localhost:4577}, and accepts tokens for either. One class feeds both, so the challenge never
 * asks the SDK for a token the gate then refuses.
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

    /**
     * The resource the challenge to {@code request} names. The Azure SDKs refuse a challenge whose resource is not a
     * parent of the host they called, so {@code {account}.vault.{rest}} (or {@code managedhsm}) names
     * {@code https://vault.{rest}} when {@code rest} is not Azure's. The port stays, because the Python and Go SDKs
     * compare it as well.
     */
    public static String challengeResource(AzureRequest request, CloudProfile cloud, boolean hsm) {
        return localResource(request, hsm).orElseGet(() -> resource(cloud, hsm));
    }

    /**
     * Whether {@code audience} is {@link #resource} or {@link #challengeResource}, ignoring case and one trailing
     * slash.
     */
    public static boolean accepts(AzureRequest request, CloudProfile cloud, boolean hsm, String audience) {
        if (audience == null) {
            return false;
        }
        String wanted = audience.endsWith("/") ? audience.substring(0, audience.length() - 1) : audience;
        return resource(cloud, hsm).equalsIgnoreCase(wanted)
                || challengeResource(request, cloud, hsm).equalsIgnoreCase(wanted);
    }

    /** The parent of an emulator host {@code {account}.vault.{rest}} (or {@code managedhsm}), or empty for another host. */
    private static Optional<String> localResource(AzureRequest request, boolean hsm) {
        String authority = RequestUrls.resolveAuthority(request);
        if (authority == null || CloudCatalog.stripKnownDnsSuffix(authority).isPresent()) {
            return Optional.empty();
        }
        String parent = authority.substring(authority.indexOf('.') + 1).toLowerCase(Locale.ROOT);
        return parent.startsWith(hsm ? "managedhsm." : "vault.") ? Optional.of("https://" + parent) : Optional.empty();
    }

    /** The cloud the routing filter resolved for {@code request}, or {@code defaultCloud} when it resolved none. */
    public static CloudProfile cloudOf(AzureRequest request, String defaultCloud) {
        if (request.scope() == null) {
            return CloudCatalog.forNameOrPublic(defaultCloud);
        }
        return request.scope().cloud();
    }
}
