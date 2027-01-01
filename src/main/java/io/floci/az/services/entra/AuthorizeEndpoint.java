package io.floci.az.services.entra;

import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.AuthorizationCode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code GET /{tenant}/oauth2/v2.0/authorize} and its v1 form {@code GET /{tenant}/oauth2/authorize}: the
 * first leg of the authorization code flow, local dev shaped. There is no consent screen: the request is
 * approved for a seeded user (selected by {@code login_hint}, a principal name or mail; the dev user otherwise) and redirected
 * straight back with a code that {@link AuthorizationCodeGrant} redeems.
 *
 * <p>The v1 form names the API by {@code resource} rather than {@code scope} (Learn, "Understand the OAuth
 * 2.0 authorization code flow in Azure AD"); the code keeps it, so the redeemed access token is issued for
 * that resource. Every redirect carries {@code session_state}, which Learn lists for the v1 response and live Entra
 * also sends from the v2 endpoint.
 * The strict storage {@code 401} challenge advertises this form as its {@code authorization_uri}.
 */
@ApplicationScoped
public class AuthorizeEndpoint implements EntraEndpoint {

    private static final String PATH = "oauth2/v2.0/authorize";
    private static final String V1_PATH = "oauth2/authorize";
    private static final List<String> RESPONSE_TYPES = List.of("code");
    /** {@code form_post} is not served: the code always comes back on the redirect URL. */
    private static final List<String> RESPONSE_MODES = List.of("query", "fragment");

    private final EntraStore store;
    private final DirectoryReader directory;
    private final EntraResponses responses;

    @Inject
    public AuthorizeEndpoint(EntraStore store, DirectoryReader directory, EntraResponses responses) {
        this.store = store;
        this.directory = directory;
        this.responses = responses;
    }

    @Override
    public boolean matches(String path) {
        return path.endsWith(PATH) || path.endsWith(V1_PATH);
    }

    @Override
    public void advertise(EntraRequest request, Map<String, Object> document) {
        document.put("authorization_endpoint", request.tenantBase() + "/" + (request.v1() ? V1_PATH : PATH));
        document.put("response_types_supported", RESPONSE_TYPES);
        document.put("response_modes_supported", RESPONSE_MODES);
    }

    @Override
    public Response handle(EntraRequest request) {
        Map<String, String> params = request.request().queryParams();
        String redirectUri = params.get("redirect_uri");
        String responseType = params.getOrDefault("response_type", "code");
        String responseMode = params.getOrDefault("response_mode", "query");
        String loginHint = params.get("login_hint");
        String clientId = params.get("client_id");
        boolean v1 = request.path().endsWith(V1_PATH);

        if (redirectUri == null || redirectUri.isBlank()) {
            return responses.error(AadstsError.MISSING_REDIRECT_URI);
        }
        if (!RESPONSE_TYPES.contains(responseType)) {
            return responses.error(AadstsError.UNSUPPORTED_RESPONSE_TYPE, responseType);
        }
        if (clientId == null || clientId.isBlank()) {
            return responses.error(AadstsError.MISSING_CLIENT_ID);
        }

        String directoryTenantId = request.directoryTenantId();
        DirectoryUser user = (loginHint == null
                ? Optional.<DirectoryUser>empty()
                : directory.userByLoginHint(directoryTenantId, loginHint))
                .or(() -> directory.user(directoryTenantId, EntraStore.DEV_USER_OBJECT_ID))
                .orElse(null);
        if (user == null) {
            return responses.error(AadstsError.NO_DEV_USER);
        }

        String code = UUID.randomUUID().toString();
        store.putAuthorizationCode(new AuthorizationCode(
                code, request.tenantId(), clientId, redirectUri, params.get("code_challenge"),
                params.getOrDefault("code_challenge_method", "plain"), params.get("scope"),
                v1Resource(v1, params), v1, user.id(), params.get("nonce"), params.get("state"),
                Instant.now().plusSeconds(300)));

        String sessionState = UUID.randomUUID().toString();
        return Response.status(Response.Status.FOUND)
                .location(URI.create(buildRedirect(redirectUri, responseMode, code, params.get("state"), sessionState)))
                .build();
    }

    /** The v1 request's {@code resource}, or null for a v2 request or a v1 one that names none. */
    private static String v1Resource(boolean v1, Map<String, String> params) {
        if (!v1) {
            return null;
        }
        String resource = params.get("resource");
        if (resource == null || resource.isBlank()) {
            return null;
        }
        return resource;
    }

    /**
     * Appends {@code code}, {@code state} and {@code session_state} as a query string
     * ({@code response_mode=query}, the default) or fragment.
     */
    private static String buildRedirect(String redirectUri, String responseMode, String code, String state,
                                        String sessionState) {
        StringBuilder location = new StringBuilder(redirectUri);
        location.append(separator(redirectUri, responseMode));
        location.append("code=").append(urlEncode(code));
        if (state != null) {
            location.append("&state=").append(urlEncode(state));
        }
        location.append("&session_state=").append(urlEncode(sessionState));
        return location.toString();
    }

    private static char separator(String redirectUri, String responseMode) {
        if ("fragment".equals(responseMode)) {
            return '#';
        }
        if (redirectUri.contains("?")) {
            return '&';
        }
        return '?';
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
