package io.floci.az.core.auth;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;

import java.util.Locale;

/**
 * The {@code WWW-Authenticate} Bearer challenge a storage {@code 401} carries. Microsoft Learn's "Authorize with
 * Microsoft Entra ID" page gives its form: {@code Bearer authorization_uri=... resource_id=...}, space separated and
 * unquoted. The authority is the emulator's own login endpoint, and the resource is the storage resource id, the same
 * in every cloud.
 */
public final class StorageChallenge {

    private StorageChallenge() {
    }

    /** The challenge for {@code request}: the emulator's base URL, and the request's tenant or the default one. */
    public static String header(AzureRequest request, EmulatorConfig config) {
        String baseUrl = authority(request, config);
        if (request.scope() == null || request.scope().tenantId() == null) {
            return value(baseUrl, config.services().entra().defaultTenantId());
        }
        return value(baseUrl, request.scope().tenantId());
    }

    /**
     * The base URL the request reached, unless it addressed the account by host ({@code {account}.blob...}): that host
     * routes to storage before Entra, so the sign-in link takes the emulator's own base URL instead.
     */
    private static String authority(AzureRequest request, EmulatorConfig config) {
        String authority = RequestUrls.resolveAuthority(request);
        if (authority == null || request.accountName() == null) {
            return RequestUrls.resolveBaseUrl(request, config);
        }
        if (authority.toLowerCase(Locale.ROOT).startsWith(request.accountName().toLowerCase(Locale.ROOT) + ".")) {
            return config.effectiveBaseUrl();
        }
        return RequestUrls.resolveBaseUrl(request, config);
    }

    /** The challenge for an authority {@code baseUrl} and {@code tenant}. */
    public static String value(String baseUrl, String tenant) {
        return "Bearer authorization_uri=" + baseUrl + "/" + tenant + "/oauth2/authorize resource_id="
                + StorageAudiences.STORAGE_RESOURCE;
    }
}
