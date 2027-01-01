package io.floci.az.services.entra;

import io.floci.az.core.FormBody;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * {@code GET} and {@code POST /{tenant}/oauth2/v2.0/logout} and the v1 form {@code /{tenant}/oauth2/logout}: where
 * an app sends the browser to sign the user out (Learn, "OpenID Connect on the Microsoft identity platform", "Send
 * a sign-out request"). It answers a redirect to {@code post_logout_redirect_uri} with the request's {@code state},
 * or a generic signed-out page when there is no URI to go to.
 *
 * <p>There is no session to end: {@link AuthorizeEndpoint} sets no cookie and approves every request. Refresh
 * tokens stay valid, as Learn's refresh token page says they do after a sign-out.
 */
@ApplicationScoped
public class LogoutEndpoint implements EntraEndpoint {

    private static final Logger LOG = Logger.getLogger(LogoutEndpoint.class);
    private static final String PATH = "oauth2/v2.0/logout";
    private static final String V1_PATH = "oauth2/logout";
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final List<String> LOOPBACK_HOSTS = List.of("localhost", "127.0.0.1");
    private static final String SIGNED_OUT_PAGE = """
            <!DOCTYPE html>
            <html lang="en">
            <head><meta charset="utf-8"><title>Sign out</title></head>
            <body>
            <h1>You signed out of your account</h1>
            <p>It's a good idea to close all browser windows.</p>
            </body>
            </html>
            """;

    private final DirectoryReader directory;

    @Inject
    public LogoutEndpoint(DirectoryReader directory) {
        this.directory = directory;
    }

    @Override
    public boolean matches(String path) {
        return path.endsWith(PATH) || path.endsWith(V1_PATH);
    }

    @Override
    public void advertise(EntraRequest request, Map<String, Object> document) {
        document.put("end_session_endpoint", request.tenantBase() + "/" + (request.v1() ? V1_PATH : PATH));
        document.put("http_logout_supported", true);
        document.put("frontchannel_logout_supported", true);
    }

    @Override
    public Response handle(EntraRequest request) {
        String method = request.request().method();
        if (!"GET".equals(method) && !"POST".equals(method)) {
            return Response.status(405).header("Allow", "GET, POST").build();
        }
        Map<String, String> params = "POST".equals(method)
                ? FormBody.parse(request.request().bodyStream())
                : request.request().queryParams();

        String requested = params.get("post_logout_redirect_uri");
        if (requested == null || requested.isBlank()) {
            return signedOutPage();
        }
        URI redirectUri = absoluteUri(requested);
        if (redirectUri == null) {
            LOG.warn("Entra: post_logout_redirect_uri is not an absolute URI; showing the signed-out page");
            return signedOutPage();
        }
        if (!allowed(request.directoryTenantId(), params.get("id_token_hint"), redirectUri)) {
            LOG.warnv("Entra: post_logout_redirect_uri {0} is not a redirect URI of the app; showing the signed-out "
                    + "page", redirectUri);
            return signedOutPage();
        }
        return Response.status(Response.Status.FOUND).location(withState(redirectUri, params.get("state"))).build();
    }

    /**
     * Whether the browser may be sent to {@code redirectUri}. An app with registered redirect URIs is held to them.
     * A request that names no app, or an app that registered none, goes where it asks, as {@link AuthorizeEndpoint}
     * lets it: MSAL.js sends no {@code client_id}, and an {@code id_token_hint} only when the app passes one. Since
     * leaving the hint out is allowed, nothing is gained by forging it and its signature is not checked.
     */
    private boolean allowed(String directoryTenantId, String idTokenHint, URI redirectUri) {
        String appId = audience(idTokenHint);
        if (appId == null) {
            return true;
        }
        List<String> registered = directory.redirectUris(directoryTenantId, appId);
        return registered.isEmpty() || registered.stream()
                .map(LogoutEndpoint::absoluteUri)
                .anyMatch(uri -> uri != null && ComparableUri.of(uri).equals(ComparableUri.of(redirectUri)));
    }

    /** The {@code aud} of an ID token, which is the app it was issued to, or null when it cannot be read. */
    private static String audience(String idToken) {
        String[] parts = idToken == null ? new String[0] : idToken.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            JsonNode audience = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1])).path("aud");
            return audience.isString() ? audience.asString() : null;
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv("Entra: id_token_hint is not a readable JWT: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * What redirect URIs are compared by (Learn, "Redirect URI restrictions and limitations"): case-sensitive,
     * without the port of a localhost URI, and with an empty path as {@code /}.
     */
    private record ComparableUri(String scheme, String authority, String path, String query, String fragment) {

        static ComparableUri of(URI uri) {
            String authority = uri.getRawAuthority();
            if (authority == null) {
                return new ComparableUri(uri.getScheme(), null, uri.getRawSchemeSpecificPart(), null,
                        uri.getRawFragment());
            }
            if (uri.getHost() != null && LOOPBACK_HOSTS.contains(uri.getHost()) && uri.getRawUserInfo() == null) {
                authority = uri.getHost();
            }
            String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            return new ComparableUri(uri.getScheme(), authority, path, uri.getRawQuery(), uri.getRawFragment());
        }
    }

    private static URI absoluteUri(String value) {
        try {
            URI uri = new URI(value);
            return uri.isAbsolute() ? uri : null;
        } catch (URISyntaxException e) {
            LOG.debugv("Entra: not a URI: {0}", e.getReason());
            return null;
        }
    }

    /** {@code redirectUri} with {@code state} in its query, ahead of the fragment a hash-routed app has. */
    private static URI withState(URI redirectUri, String state) {
        if (state == null) {
            return redirectUri;
        }
        String uri = redirectUri.toString();
        int hash = uri.indexOf('#');
        String base = hash < 0 ? uri : uri.substring(0, hash);
        String fragment = hash < 0 ? "" : uri.substring(hash);
        return URI.create(base + (base.contains("?") ? "&" : "?") + "state="
                + URLEncoder.encode(state, StandardCharsets.UTF_8) + fragment);
    }

    private static Response signedOutPage() {
        return Response.ok(SIGNED_OUT_PAGE, MediaType.TEXT_HTML_TYPE.withCharset(StandardCharsets.UTF_8.name()))
                .build();
    }
}
