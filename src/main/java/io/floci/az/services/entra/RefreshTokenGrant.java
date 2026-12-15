package io.floci.az.services.entra;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;

/** Redeems an opaque, directory-backed user session at the v2 token endpoint. */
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
     * The refreshed token's {@code aud} and {@code scp}, the {@code scope} the response reports, and the scopes
     * consented to (which decide the ID token).
     */
    private record Access(String audience, String scp, String responseScope, String consent) {
    }

    /**
     * A grant for a resource keeps minting tokens for it. At v1 the refresh request's {@code resource} comes first:
     * Learn's v1 code flow page sends it and says a refresh token is valid for every resource the client has
     * consent for. At v2 a request that names scopes is for those scopes, as before; one that names none keeps the
     * grant's resource. Any other grant mints a token for the client, as v2 always has.
     */
    private static Access access(RefreshToken grant, TokenRequest request) {
        String resource = resource(grant, request);
        if (resource != null) {
            String scp = grant.resourceScp() == null ? Scopes.USER_IMPERSONATION : grant.resourceScp();
            String responseScope = request.v2() ? Scopes.resourceScope(resource, scp) : scp;
            return new Access(resource, scp, responseScope, grant.scope());
        }
        String scope = request.scope() == null || request.scope().isBlank() ? grant.scope() : request.scope();
        return new Access(request.appId(), Scopes.delegatedScopes(scope), Scopes.normalize(scope), scope);
    }

    private static String resource(RefreshToken grant, TokenRequest request) {
        if (!request.v2()) {
            return v1Resource(grant, request);
        }
        if (request.scope() == null || request.scope().isBlank()) {
            return grant.resource();
        }
        return null;
    }

    private static String v1Resource(RefreshToken grant, TokenRequest request) {
        String formResource = request.form().get("resource");
        if (formResource == null || formResource.isBlank()) {
            return grant.resource();
        }
        return formResource;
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

        Access access = access(grant, request);
        String accessToken = issuer.issue(new TokenIssuer.TokenSpec(request.tenantId(), request.issuer(),
                access.audience(), user.id(), user.id(), request.appId(), access.scp(), request.tokenVersion(), null,
                request.lifetimeSeconds()), TokenIssuer.userClaims(request.tokenVersion(), user.userPrincipalName()));
        String idToken = Scopes.values(access.consent()).contains("openid") ? issuer.issueIdToken(
                new TokenIssuer.TokenSpec(request.tenantId(), request.issuer(), request.appId(), user.id(), user.id(),
                        request.appId(), Scopes.normalize(access.consent()), request.tokenVersion(), null,
                        request.lifetimeSeconds()), null, user.displayName(), user.userPrincipalName(), user.mail())
                : null;
        RefreshToken replacement = new RefreshToken(grant.tenantId(), grant.directoryTenantId(), grant.clientId(),
                grant.userObjectId(), grant.scope(), grant.confidentialClient(), grant.spa(),
                grant.spa() ? grant.expiresAt() : expiry(false), grant.resource(), grant.resourceScp());
        String renewed = store.renewRefreshToken(token, grant, replacement).orElse(null);
        if (renewed == null) {
            return responses.error(AadstsError.REFRESH_TOKEN_INVALID);
        }
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(user.id(), grant.directoryTenantId()) : null;
        if (!request.v2()) {
            return responses.v1Token(new EntraResponses.V1Token(accessToken, access.audience(),
                    access.responseScope(), idToken, renewed, clientInfo));
        }
        return responses.token(accessToken, idToken, request.lifetimeSeconds(), access.responseScope(), clientInfo,
                renewed);
    }
}
