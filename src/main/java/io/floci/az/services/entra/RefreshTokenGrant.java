package io.floci.az.services.entra;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Redeems an opaque, directory-backed user session at the v1 and v2 token endpoints. */
@ApplicationScoped
public class RefreshTokenGrant implements GrantHandler {
    private final EntraStore store;
    private final DirectoryReader directory;
    private final TokenIssuer issuer;
    private final EntraResponses responses;
    private final ClientAuthenticator authenticator;
    private final EmulatorConfig config;

    @Inject
    public RefreshTokenGrant(EntraStore store, DirectoryReader directory, TokenIssuer issuer,
                             EntraResponses responses, ClientAuthenticator authenticator, EmulatorConfig config) {
        this.store = store;
        this.directory = directory;
        this.issuer = issuer;
        this.responses = responses;
        this.authenticator = authenticator;
        this.config = config;
    }

    static Instant expiry(boolean spa) {
        return Instant.now().plus(Duration.ofDays(spa ? 1 : 90));
    }

    /**
     * The refreshed token's {@code aud} and {@code scp}, the {@code scope} the response reports, the scopes consented
     * to (which decide the ID token), and the resource the token is for (null when it is for scopes or a sign-in).
     */
    private record Access(String audience, String scp, String responseScope, String consent, String resource) {
    }

    /**
     * A grant for a resource keeps minting tokens for it. At v1 the refresh request's {@code resource} comes first:
     * Learn's v1 code flow page sends it and says a refresh token is valid for every resource the client has
     * consent for. Without one, live Entra kept the resource the last refresh asked for. At v2 a request that names
     * scopes is for those scopes, as before, unless they name the grant's resource; one that names none keeps the
     * grant's resource. Any other grant mints a
     * token for the client: at v2 for its scopes, at v1 as a sign-in, which live Entra answered with no
     * {@code resource} or {@code scope}.
     */
    private static Access access(RefreshToken grant, TokenRequest request) {
        String resource = resource(grant, request);
        if (resource != null && namesScopes(request)) {
            String scp = requestedPermissions(grant, resource, request.scope());
            return new Access(resource, scp, Scopes.resourceScope(resource, scp, request.graphUrl()), request.scope(),
                    resource);
        }
        if (resource != null) {
            String scp = permissions(grant, resource);
            String responseScope = request.v2() ? Scopes.resourceScope(resource, scp, request.graphUrl()) : scp;
            return new Access(resource, scp, responseScope, grant.scope(), resource);
        }
        String scope = request.scope() == null || request.scope().isBlank() ? grant.scope() : request.scope();
        if (!request.v2()) {
            return new Access(request.appId(), Scopes.delegatedScopes(scope), null, scope, null);
        }
        return new Access(request.appId(), Scopes.delegatedScopes(scope), Scopes.normalize(scope), scope, null);
    }

    /**
     * The {@code scp} of a token for {@code resource}: the grant's own permissions for its resource, those its scopes
     * name for another, else {@code user_impersonation}. Live Entra refreshed a Graph grant with nine permissions
     * for Key Vault and for ARM as {@code scp=user_impersonation}, and back for Graph with all nine.
     */
    private static String permissions(RefreshToken grant, String resource) {
        if (Scopes.sameResource(resource, grant.resource())) {
            return grant.resourceScp() == null ? Scopes.USER_IMPERSONATION : grant.resourceScp();
        }
        String named = Scopes.normalize(Scopes.v1Permissions(resource, grant.scope(), true));
        if (named == null) {
            return Scopes.USER_IMPERSONATION;
        }
        return named;
    }

    private static boolean namesScopes(TokenRequest request) {
        return request.v2() && request.scope() != null && !request.scope().isBlank();
    }

    /**
     * The {@code scp} of a v2 refresh whose scopes name the grant's resource: the held permissions those scopes ask
     * for, so a narrower request gets a narrower token. The resource's {@code .default}, or scopes naming only OIDC
     * scopes, keep every permission the grant holds. A request for a permission the grant never held is refused
     * first, by {@link #asksForUnheldPermission}. Not probed live.
     */
    private static String requestedPermissions(RefreshToken grant, String resource, String scope) {
        String held = permissions(grant, resource);
        if (namesDefault(resource, scope)) {
            return held;
        }
        Set<String> heldSet = Scopes.values(held);
        List<String> kept = Scopes.values(Scopes.v1Permissions(resource, scope, true)).stream()
                .filter(heldSet::contains).toList();
        if (kept.isEmpty()) {
            return held;
        }
        return String.join(" ", kept);
    }

    /**
     * Whether a v2 refresh for the grant's resource names a permission of it that the grant never held. Learn's v2
     * code flow says a refresh's scopes must be within those of the original authorization request, so such a
     * refresh is refused rather than narrowed or widened. The OIDC scopes a client sends alongside, such as
     * {@code openid offline_access}, are not permissions of the resource and never count, and permissions compare
     * without case, as Entra's scopes do. A grant from a v1 {@code resource} request holds {@code user_impersonation}
     * only as the emulator's stand-in for the permissions Entra would have consented, so it is never refused. The
     * error is the {@code invalid_scope} (AADSTS70011) response that page shows for its refresh leg. Not probed live.
     */
    private static boolean asksForUnheldPermission(RefreshToken grant, TokenRequest request) {
        if (!namesScopes(request)) {
            return false;
        }
        String resource = resource(grant, request);
        if (resource == null) {
            return false;
        }
        if (namesDefault(resource, request.scope())) {
            return false;
        }
        Set<String> held = lowerCased(Scopes.values(permissions(grant, resource)));
        if (held.equals(Set.of(Scopes.USER_IMPERSONATION.toLowerCase(Locale.ROOT)))) {
            return false;
        }
        return lowerCased(Scopes.values(Scopes.v1Permissions(resource, request.scope(), true))).stream()
                .filter(permission -> !Scopes.OIDC_RESERVED.contains(permission))
                .anyMatch(permission -> !held.contains(permission));
    }

    private static Set<String> lowerCased(Set<String> values) {
        return values.stream().map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    private static boolean namesDefault(String resource, String scope) {
        String suffix = "/.default";
        return Scopes.values(scope).stream().filter(value -> value.endsWith(suffix))
                .anyMatch(value -> Scopes.sameResource(resource, value.substring(0, value.length() - suffix.length())));
    }

    private static String resource(RefreshToken grant, TokenRequest request) {
        if (!request.v2()) {
            return v1Resource(grant, request);
        }
        if (request.scope() == null || request.scope().isBlank()) {
            return currentResource(grant);
        }
        return scopedResource(grant, request.scope());
    }

    /**
     * A v2 request whose scopes name the resource the grant is for, such as the
     * {@code https://storage.azure.com/user_impersonation} its last response reported, keeps that resource; a client
     * that echoes the scope back would otherwise get a token for itself. Not probed live. Scopes for anything else
     * are for the client, as before.
     */
    private static String scopedResource(RefreshToken grant, String scope) {
        String current = currentResource(grant);
        if (current == null) {
            return null;
        }
        if (!Scopes.sameResource(current, Scopes.v1Resource(scope, true))) {
            return null;
        }
        return current;
    }

    private static String v1Resource(RefreshToken grant, TokenRequest request) {
        String formResource = request.form().get("resource");
        if (formResource == null || formResource.isBlank()) {
            return currentResource(grant);
        }
        return formResource;
    }

    private static String currentResource(RefreshToken grant) {
        if (grant.lastResource() != null) {
            return grant.lastResource();
        }
        return grant.resource();
    }

    /**
     * The resource a later v1 refresh without one falls back to: what this v1 refresh was for. A v2 refresh carries
     * the earlier choice forward, so a scoped v2 renewal in between does not undo a switch made at v1. Not probed live.
     */
    private static String lastResource(RefreshToken grant, TokenRequest request, Access access) {
        if (request.v2()) {
            return grant.lastResource();
        }
        return access.resource();
    }

    @Override
    public String grantType() {
        return "refresh_token";
    }

    @Override
    public Response handle(TokenRequest request) {
        String token = request.form().get("refresh_token");
        if (token == null || token.isBlank()) {
            return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, "refresh_token");
        }
        if (request.clientId() == null) {
            return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, "client_id");
        }
        RefreshToken grant = store.getRefreshToken(token).orElse(null);
        if (grant == null || !request.clientId().equals(grant.clientId())
                || !request.tenantId().equals(grant.tenantId())
                || !request.directoryTenantId().equals(grant.directoryTenantId())) {
            return responses.error(AadstsError.REFRESH_TOKEN_INVALID);
        }
        if (!grant.expiresAt().isAfter(Instant.now())) {
            return responses.error(grant.spa() ? AadstsError.SPA_REFRESH_TOKEN_EXPIRED : AadstsError.REFRESH_TOKEN_EXPIRED);
        }
        if (grant.confidentialClient() && authenticator.enforced() && !request.clientCredentialPresent()) {
            return responses.error(AadstsError.MISSING_CLIENT_CREDENTIAL);
        }
        DirectoryUser user = directory.user(grant.directoryTenantId(), grant.userObjectId()).orElse(null);
        if (user == null || (config.services().entra().validateUserCredentials()
                && (!user.accountEnabled() || user.passwordChangeRequired()))) {
            return responses.error(AadstsError.REFRESH_TOKEN_INVALID);
        }
        if (asksForUnheldPermission(grant, request)) {
            return responses.error(AadstsError.INVALID_SCOPE);
        }

        Access access = access(grant, request);
        String accessToken = issuer.issue(new TokenIssuer.TokenSpec(request.tenantId(), request.issuer(),
                access.audience(), user.id(), user.id(), request.appId(), access.scp(), request.tokenVersion(), null,
                request.lifetimeSeconds()), TokenIssuer.userClaims(request.tokenVersion(), user.userPrincipalName()));
        // Live Entra's v1 refreshes carried no id_token, even for a grant that consented to openid.
        String idToken = request.v2() && Scopes.values(access.consent()).contains("openid") ? issuer.issueIdToken(
                new TokenIssuer.TokenSpec(request.tenantId(), request.issuer(), request.appId(), user.id(), user.id(),
                        request.appId(), Scopes.normalize(access.consent()), request.tokenVersion(), null,
                        request.lifetimeSeconds()), null, user.displayName(), user.userPrincipalName(), user.mail())
                : null;
        RefreshToken replacement = new RefreshToken(grant.tenantId(), grant.directoryTenantId(), grant.clientId(),
                grant.userObjectId(), grant.scope(), grant.confidentialClient(), grant.spa(),
                grant.spa() ? grant.expiresAt() : expiry(false), grant.resource(), grant.resourceScp(),
                lastResource(grant, request, access));
        String renewed = store.renewRefreshToken(token, grant, replacement).orElse(null);
        if (renewed == null) {
            return responses.error(AadstsError.REFRESH_TOKEN_INVALID);
        }
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(user.id(), grant.directoryTenantId()) : null;
        if (!request.v2()) {
            return responses.v1Token(new EntraResponses.V1Token(accessToken, access.resource(),
                    access.responseScope(), idToken, renewed, clientInfo));
        }
        return responses.token(accessToken, idToken, request.lifetimeSeconds(), access.responseScope(), clientInfo,
                renewed);
    }
}
