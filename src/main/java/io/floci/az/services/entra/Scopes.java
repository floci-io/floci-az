package io.floci.az.services.entra;

import io.floci.az.core.cloud.CloudCatalog;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads the audience and the {@code scp} claim out of a {@code scope} (or v1 {@code resource}) value. */
final class Scopes {

    /** OIDC scopes that ask for an id token or a refresh token, never for resource access. */
    private static final Set<String> OIDC_RESERVED = Set.of("openid", "profile", "email", "offline_access");

    /** The permission a token for a v1 {@code resource} carries; Learn's v1 code flow page gives it as the default. */
    static final String USER_IMPERSONATION = "user_impersonation";

    /**
     * Microsoft Graph's app id. Live Entra redeemed a v2 code for {@code openid User.Read offline_access} at the v1
     * token endpoint as a token with this {@code aud} and {@code resource}: a bare permission is a Graph one.
     */
    static final String GRAPH_APP_ID = "00000003-0000-0000-c000-000000000000";

    /** {@code {app id}/{permission}}: a GUID, a slash, and a permission with no further slash. */
    private static final Pattern APP_ID_SCOPE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/[^/]+");

    private Scopes() {
    }

    /**
     * The resource a v1 token for {@code scope} is for: that of its first {@code {resource}/{permission}} scope, else
     * Graph when {@code bareIsGraph} and a scope is a bare permission such as {@code User.Read}; null when the scope
     * names no resource at all.
     */
    static String v1Resource(String scope, boolean bareIsGraph) {
        for (String value : values(scope)) {
            if (isPermissionScope(value)) {
                return value.substring(0, value.lastIndexOf('/'));
            }
        }
        if (bareIsGraph && !barePermissions(scope).isEmpty()) {
            return GRAPH_APP_ID;
        }
        return null;
    }

    /**
     * The permissions {@code scope} asks of {@code resource}, space separated and in order; blank when it asks none.
     * A v1 token is for one resource, so the scopes for others are left out. For Graph, live Entra put the bare
     * permissions first and kept the OIDC scopes after them, as Graph permissions: {@code User.Read openid
     * offline_access} for a request of {@code openid User.Read offline_access}. Bare permissions count as Graph ones
     * only when {@code bareIsGraph}: a v1 authorize code's bare scopes are a sign-in's, not Graph's.
     */
    static String v1Permissions(String resource, String scope, boolean bareIsGraph) {
        boolean bare = bareIsGraph && isGraph(resource);
        Set<String> permissions = new LinkedHashSet<>();
        if (bare) {
            permissions.addAll(barePermissions(scope));
        }
        // Graph's three spellings (bare, its URL, its app id) name one resource, so a v2 code mixing them is unprobed
        // but keeps every Graph permission.
        for (String value : values(scope)) {
            if (!isPermissionScope(value)) {
                continue;
            }
            int slash = value.lastIndexOf('/');
            if (!sameResource(resource, value.substring(0, slash))) {
                continue;
            }
            permissions.add(permissionClaim(value.substring(slash + 1)));
        }
        if (!bare || !GRAPH_APP_ID.equals(resource)) {
            return String.join(" ", permissions);
        }
        for (String value : values(scope)) {
            if (OIDC_RESERVED.contains(value)) {
                permissions.add(value);
            }
        }
        return String.join(" ", permissions);
    }

    /** Microsoft Graph by its app id or by its URL in any cloud. */
    static boolean isGraph(String resource) {
        if (resource == null) {
            return false;
        }
        String trimmed = withoutTrailingSlash(resource);
        if (GRAPH_APP_ID.equalsIgnoreCase(trimmed)) {
            return true;
        }
        return CloudCatalog.all().stream()
                .anyMatch(cloud -> withoutTrailingSlash(cloud.endpoints().microsoftGraph()).equalsIgnoreCase(trimmed));
    }

    /**
     * Whether two resource ids name one resource: Graph in any spelling, or the same id give or take a trailing slash,
     * which {@link #resourceScope} does not double when it writes a v2 scope back.
     */
    static boolean sameResource(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (isGraph(a) && isGraph(b)) {
            return true;
        }
        return withoutTrailingSlash(a).equals(withoutTrailingSlash(b));
    }

    private static String withoutTrailingSlash(String resource) {
        if (resource.endsWith("/")) {
            return resource.substring(0, resource.length() - 1);
        }
        return resource;
    }

    /** {@code .default} names every consented permission; the emulator's resources have one, user_impersonation. */
    private static String permissionClaim(String permission) {
        if (".default".equals(permission)) {
            return USER_IMPERSONATION;
        }
        return permission;
    }

    private static Set<String> barePermissions(String scope) {
        Set<String> bare = new LinkedHashSet<>();
        for (String value : values(scope)) {
            if (OIDC_RESERVED.contains(value) || value.contains("/")) {
                continue;
            }
            bare.add(value);
        }
        return bare;
    }

    /**
     * A {@code {scheme}://host/permission} or {@code {app id}/permission} scope, with a non-empty permission after the
     * last slash. Learn's scopes page allows a resource's app id in place of its URI.
     */
    static boolean isPermissionScope(String value) {
        if (APP_ID_SCOPE.matcher(value).matches()) {
            return true;
        }
        int scheme = value.indexOf("://");
        if (scheme < 0) {
            return false;
        }
        int slash = value.lastIndexOf('/');
        if (slash <= scheme + 2) {
            return false;
        }
        return slash < value.length() - 1;
    }

    /**
     * {@code {resource}/{permission}} for each space-separated permission, the v2 form of a resource's permissions,
     * without a doubled slash. Graph is written as {@code graphUrl}, the request's cloud's Graph URL, the form Learn's
     * v2 code flow page answers with.
     */
    static String resourceScope(String resource, String permissions, String graphUrl) {
        String named = isGraph(resource) ? withoutTrailingSlash(graphUrl) : resource;
        String prefix = named.endsWith("/") ? named : named + "/";
        return String.join(" ", Arrays.stream(permissions.trim().split("\\s+"))
                .map(permission -> prefix + permission).toList());
    }

    static Set<String> values(String scope) {
        return scope == null || scope.isBlank() ? Set.of()
                : new LinkedHashSet<>(Arrays.asList(scope.trim().split("\\s+")));
    }

    /** v2.0 client_credentials scope is {@code {resource}/.default}; the audience is the resource. */
    static String clientCredentialsAudience(String scope, String baseUrl) {
        String first = firstScope(scope, baseUrl);
        if (first.endsWith("/.default")) {
            return first.substring(0, first.length() - "/.default".length());
        }
        return first;
    }

    /** Delegated access tokens retain OIDC consent so UserInfo can enforce it. */
    static String delegatedScopes(String scope) {
        if (scope == null || scope.isBlank()) {
            return null;
        }
        return String.join(" ", Arrays.stream(scope.trim().split("\\s+"))
                .filter(value -> !"offline_access".equals(value)).toList());
    }

    /** The first requested scope, or the base URL when none was sent. */
    static String firstScope(String scope, String baseUrl) {
        if (scope == null || scope.isBlank()) {
            return baseUrl;
        }
        return scope.split("\\s+")[0];
    }

    /** The {@code scp} claim: the requested scopes minus the OIDC reserved ones, or null when none remain. */
    static String normalize(String scope) {
        if (scope == null || scope.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String s : scope.split("\\s+")) {
            if (OIDC_RESERVED.contains(s)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(s);
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
