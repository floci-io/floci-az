package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.az.services.entra.TenantResolver;
import io.floci.az.services.entra.TokenValidator;
import io.floci.az.services.entra.TokenValidator.Rejection;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The signed-in user's own resources: {@code GET /v1.0/me} and {@code GET /v1.0/me/memberOf}.
 *
 * <p>Unlike the rest of the slice these need a token, since the token is what says who "me" is: a delegated one this
 * emulator issued. The user is looked up in the directory of the token's tenant.
 */
final class GraphMe {

    /** Microsoft Graph's application id, which is the audience of a v2 access token for Graph. */
    private static final String GRAPH_APP_ID = "00000003-0000-0000-c000-000000000000";

    private final GraphDirectoryStore store;
    private final GraphResponses responses;
    private final TokenValidator tokens;
    private final TenantResolver tenants;
    private final GraphUsers users;
    private final GraphGroups groups;
    /** The Graph endpoint of the request's cloud, for tokens whose audience names no cloud. */
    private final String requestGraphEndpoint;

    GraphMe(GraphDirectoryStore store, GraphResponses responses, TokenValidator tokens, TenantResolver tenants,
            GraphUsers users, GraphGroups groups, String requestGraphEndpoint) {
        this.store = store;
        this.responses = responses;
        this.tokens = tokens;
        this.tenants = tenants;
        this.users = users;
        this.groups = groups;
        this.requestGraphEndpoint = requestGraphEndpoint;
    }

    /** Answers {@code me} and {@code me/memberOf}; null for any other path. */
    Response handle(AzureRequest request, String[] segments) {
        boolean me = segments.length == 1 && "me".equals(segments[0]);
        boolean memberOf = segments.length == 2 && "me".equals(segments[0]) && "memberOf".equals(segments[1]);
        if (!me && !memberOf) {
            return null;
        }
        if (!"GET".equals(request.method())) {
            return responses.methodNotAllowed();
        }

        String authorization = request.headers() == null ? null
                : request.headers().getHeaderString(HttpHeaders.AUTHORIZATION);
        BearerClaims caller = BearerClaims.parse(authorization);
        Optional<Rejection> rejection = tokens.validate(authorization, audience -> acceptsAudience(audience, caller));
        if (rejection.isPresent()) {
            return unauthorized(rejection.get());
        }
        if (!"user".equalsIgnoreCase(caller.idtyp())) {
            return responses.error(400, "BadRequest", "/me request is only valid with delegated authentication flow.");
        }

        String tenantId = tenants.resolve(caller.claims().get("tid"), null).directoryTenantId();
        Optional<DirectoryObject> user = caller.oid() == null ? Optional.empty()
                : store.get(tenantId, DirectoryEntitySet.USERS, caller.oid());
        if (user.isEmpty()) {
            return responses.notFound(String.valueOf(caller.oid()));
        }
        String graphEndpoint = graphEndpoint(caller.claims().get("aud")).orElse(requestGraphEndpoint);
        return me ? profile(user.get(), request.queryParams().get("$select"), graphEndpoint)
                : memberOf(tenantId, user.get(), request, graphEndpoint);
    }

    private Response profile(DirectoryObject user, String select, String graphEndpoint) {
        Map<String, Object> properties = users.user(user);
        Map<String, Object> body = new LinkedHashMap<>();
        if (select == null || select.isBlank()) {
            body.put("@odata.context", graphEndpoint + "/v1.0/$metadata#users/$entity");
            body.putAll(properties);
            return responses.json(200, body);
        }
        List<String> selected = Arrays.stream(select.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .distinct().toList();
        for (String property : selected) {
            if (!properties.containsKey(property)) {
                return responses.badRequest("$select supports the default user properties only; '" + property
                        + "' is not one of them.");
            }
        }
        body.put("@odata.context", graphEndpoint + "/v1.0/$metadata#users(" + String.join(",", selected) + ")/$entity");
        selected.forEach(property -> body.put(property, properties.get(property)));
        return responses.json(200, body);
    }

    private Response memberOf(String tenantId, DirectoryObject user, AzureRequest request, String graphEndpoint) {
        for (String option : List.of("$filter", "$expand", "$search")) {
            if (request.queryParams().containsKey(option)) {
                return responses.badRequest(option + " is not supported for memberOf.");
            }
        }
        List<Map<String, Object>> value = store.linkSources(tenantId, GraphDirectoryStore.MEMBERS, user.id()).stream()
                .map(id -> store.get(tenantId, DirectoryEntitySet.GROUPS, id))
                .flatMap(Optional::stream)
                .sorted(Comparator.comparing(DirectoryObject::id))
                .map(this::directoryObject)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", graphEndpoint + "/v1.0/$metadata#directoryObjects");
        body.put("value", value);
        return responses.json(200, body);
    }

    private Map<String, Object> directoryObject(DirectoryObject group) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.type", "#microsoft.graph.group");
        body.putAll(groups.group(group));
        body.remove("@odata.context");
        return body;
    }

    /**
     * Graph's own audiences in any cloud, since the token says which cloud it was issued in, or the caller's client id:
     * a local v2 token for a resource no application registers names its client as audience, as
     * {@code oidc/userinfo} accepts too.
     */
    private boolean acceptsAudience(String audience, BearerClaims caller) {
        return GRAPH_APP_ID.equals(audience) || graphEndpoint(audience).isPresent()
                || (!audience.isBlank() && audience.equals(caller.appId()));
    }

    /** The Graph endpoint {@code audience} names, give or take a trailing slash; empty when it names none. */
    private static Optional<String> graphEndpoint(String audience) {
        return audience == null ? Optional.empty() : CloudCatalog.all().stream()
                .map(cloud -> cloud.endpoints().microsoftGraph())
                .filter(stripTrailingSlash(audience)::equals)
                .findFirst();
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private Response unauthorized(Rejection rejection) {
        String message = switch (rejection.reason()) {
            case MISSING -> "Access token is empty.";
            case AUDIENCE -> "Access token validation failure. Invalid audience.";
            case INVALID, EXPIRED -> rejection.message();
        };
        Response error = responses.error(401, "InvalidAuthenticationToken", message);
        return Response.fromResponse(error).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build();
    }
}
