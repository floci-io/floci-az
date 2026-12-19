package io.floci.az.services.search;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.search.SearchModels.SearchServiceResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.Locale;
import java.util.Optional;

/**
 * Who may call the data plane of a search service.
 *
 * <p>By default anyone may, with any credential or none, and a service ARM never declared is served like a
 * declared one, as Key Vault and Email serve an account with no ARM resource. With
 * {@code floci-az.parity-overrides.strict-search-keys} (on from {@code parity: strict}) the service must exist
 * and the caller must send one of its admin keys in {@code api-key}, or a Bearer token where the service takes
 * one. A service takes a Bearer token when its {@code authOptions} is {@code aadOrApiKey}, or when it disables
 * local authentication ({@code disableLocalAuth: true}), which also refuses every key. The default
 * {@code apiKeyOnly} means "only the API key can be used". A Bearer token is not validated: {@code strict-tokens}
 * applies to ARM requests only.
 *
 * <p>The refusals are the ones a real service answers: a request with no credential is {@code 401} with a Bearer
 * challenge naming the tenant's authority and the search audience, a Bearer token the service does not take is
 * {@code 401} {@code invalid_token}, both with no body, and a key that is not the service's is {@code 403}.
 */
@ApplicationScoped
public class SearchAuth {

    private static final String API_KEY_HEADER = "api-key";
    private static final String BEARER_PREFIX = "bearer ";
    /** The token audience of Azure AI Search in the public cloud; the national clouds use their search suffix. */
    private static final String PUBLIC_AUDIENCE = "https://search.azure.com"; // cloud-literal: public-cloud token audience, not in clouds.json
    private static final String INVALID_TOKEN_CHALLENGE = "Bearer realm=\"Azure Cognitive Search\""
            + " error=\"invalid_token\" error_description=\"Authentication token failed validation.\"";

    private final EmulatorConfig config;

    @Inject
    public SearchAuth(EmulatorConfig config) {
        this.config = config;
    }

    /** Whether the strict key check runs, so the caller must look the service up. */
    public boolean enforced() {
        return config.strictSearchKeys();
    }

    /**
     * The refusal for a management request (indexes, statistics, document writes) on {@code service}, or empty
     * when it may go on. A query key reads documents only, so it is refused here.
     */
    public Optional<Response> refuseManagement(AzureRequest req, Optional<SearchServiceResource> service) {
        return refuse(req, service, false);
    }

    /**
     * The refusal for a request that reads documents (a lookup or a count) on {@code service}, or empty when it may
     * go on. A query key is enough: the spec gives query keys "read-only access to the documents collection of an
     * index". Azure's answer to a query key was not recorded.
     */
    public Optional<Response> refuseDocumentRead(AzureRequest req, Optional<SearchServiceResource> service) {
        return refuse(req, service, true);
    }

    private Optional<Response> refuse(AzureRequest req, Optional<SearchServiceResource> service,
                                      boolean queryKeyAllowed) {
        if (!config.strictSearchKeys()) {
            return Optional.empty();
        }
        if (service.isEmpty()) {
            return Optional.of(SearchErrors.forbidden());
        }
        String authorization = req.headers().getHeaderString("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return takesTokens(service.get()) ? Optional.empty()
                    : Optional.of(SearchErrors.unauthorized(INVALID_TOKEN_CHALLENGE));
        }
        String key = req.headers().getHeaderString(API_KEY_HEADER);
        if (key == null) {
            return Optional.of(SearchErrors.unauthorized(challenge(req)));
        }
        if (localAuthDisabled(service.get())) {
            return Optional.of(SearchErrors.forbidden());
        }
        boolean admin = key.equals(service.get().primaryKey()) || key.equals(service.get().secondaryKey());
        boolean query = queryKeyAllowed && service.get().queryKeys().stream().anyMatch(q -> key.equals(q.key()));
        return admin || query ? Optional.empty() : Optional.of(SearchErrors.forbidden());
    }

    /**
     * The challenge of a request with no credential: Azure names {@code {login}/{tenant}/oauth2/authorize} and the
     * search audience. The authority here is the emulator's own login endpoint, as the ARM challenges are.
     */
    String challenge(AzureRequest req) {
        String tenant = req.scope() != null && req.scope().tenantId() != null
                ? req.scope().tenantId() : config.services().entra().defaultTenantId();
        return "Bearer authorization=\"" + authority(req) + "/" + tenant
                + "/oauth2/authorize\" resource=\"" + audience(SearchArmService.cloud(req)) + "\"";
    }

    /**
     * The base URL the request reached, unless it addressed the service by host ({@code {service}.search...}): that
     * host routes to search before Entra, so the sign-in link takes the emulator's own base URL instead. A caller
     * that reached search over HTTPS, directly or through a proxy that sends {@code X-Forwarded-Proto}, gets its
     * HTTPS form, so it is not sent to sign in over HTTP; an HTTPS base URL is never downgraded.
     */
    private String authority(AzureRequest req) {
        String authority = RequestUrls.resolveAuthority(req);
        if (authority == null || req.accountName() == null) {
            return RequestUrls.resolveBaseUrl(req, config);
        }
        if (!authority.toLowerCase(Locale.ROOT).startsWith(req.accountName().toLowerCase(Locale.ROOT) + ".")) {
            return RequestUrls.resolveBaseUrl(req, config);
        }
        if ("https".equals(RequestUrls.resolveScheme(req))) {
            return config.baseUrlHttps();
        }
        return config.effectiveBaseUrl();
    }

    private static String audience(CloudProfile cloud) {
        if (CloudCatalog.PUBLIC_CLOUD.equals(cloud.name())) {
            return PUBLIC_AUDIENCE;
        }
        return cloud.suffix(CloudSuffix.SEARCH).map(suffix -> "https://" + suffix).orElse(PUBLIC_AUDIENCE);
    }

    /** Whether the service takes Microsoft Entra tokens: {@code aadOrApiKey}, or local authentication disabled. */
    private static boolean takesTokens(SearchServiceResource service) {
        return localAuthDisabled(service)
                || ArmJson.cast(service.properties().get("authOptions")).get("aadOrApiKey") != null;
    }

    /** Whether the service takes Microsoft Entra tokens only, so no API key is accepted. */
    private static boolean localAuthDisabled(SearchServiceResource service) {
        return Boolean.TRUE.equals(service.properties().get("disableLocalAuth"));
    }
}
