package io.floci.az.services.entra;

import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.AuthorizationCode;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

import static io.floci.az.services.entra.Scopes.USER_IMPERSONATION;

/**
 * {@code grant_type=authorization_code}: redeems a single-use code from {@link AuthorizeEndpoint}.
 * Verifies that the tenant, {@code redirect_uri} and {@code client_id} match the {@code /authorize}
 * request and checks the PKCE {@code code_verifier}, then issues an access token plus an ID token
 * (echoing the original {@code nonce}) for the code's user.
 */
@ApplicationScoped
public class AuthorizationCodeGrant implements GrantHandler {

    private static final Logger LOG = Logger.getLogger(AuthorizationCodeGrant.class);

    private final TokenIssuer tokenIssuer;
    private final EntraStore store;
    private final DirectoryReader directory;
    private final EntraResponses responses;
    private final ClientAuthenticator authenticator;

    @Inject
    public AuthorizationCodeGrant(TokenIssuer tokenIssuer, EntraStore store, DirectoryReader directory,
                                  EntraResponses responses, ClientAuthenticator authenticator) {
        this.tokenIssuer = tokenIssuer;
        this.store = store;
        this.directory = directory;
        this.responses = responses;
        this.authenticator = authenticator;
    }

    @Override
    public String grantType() {
        return "authorization_code";
    }

    @Override
    public Response handle(TokenRequest request) {
        String code = request.form().get("code");
        if (code == null || code.isBlank()) {
            return responses.error(AadstsError.MISSING_CODE);
        }
        Optional<AuthorizationCode> stored = store.consumeAuthorizationCode(code);
        if (stored.isEmpty()) {
            return responses.error(AadstsError.CODE_INVALID);
        }
        AuthorizationCode authCode = stored.get();
        if (authCode.expiresAt().isBefore(Instant.now())) {
            return responses.error(AadstsError.CODE_EXPIRED);
        }
        if (!request.tenantId().equals(authCode.tenantId())) {
            return responses.error(AadstsError.CODE_TENANT_MISMATCH);
        }
        String redirectUri = request.form().get("redirect_uri");
        if (redirectUri == null || !redirectUri.equals(authCode.redirectUri())) {
            return responses.error(AadstsError.REDIRECT_URI_MISMATCH);
        }
        String clientId = request.clientId();
        if (clientId == null || !clientId.equals(authCode.clientId())) {
            return responses.error(AadstsError.CLIENT_ID_MISMATCH);
        }
        if (!verifyPkce(authCode, request.form().get("code_verifier"))) {
            return responses.error(AadstsError.PKCE_MISMATCH);
        }
        DirectoryUser user = directory.user(request.directoryTenantId(), authCode.userObjectId()).orElse(null);
        if (user == null) {
            return responses.error(AadstsError.CODE_UNKNOWN_USER);
        }

        String appId = request.appId();
        boolean confidential = request.clientCredentialPresent()
                || directory.hasRedirectUri(request.directoryTenantId(), appId, "web", authCode.redirectUri());
        if (confidential && authenticator.enforced() && !request.clientCredentialPresent()) {
            return responses.error(AadstsError.MISSING_CLIENT_CREDENTIAL);
        }
        String scp = Scopes.normalize(authCode.scope());
        AccessGrant grant = accessGrant(authCode, request);
        String accessToken = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), grant.audience(), user.id(), user.id(), appId,
                grant.scp(), request.tokenVersion(), null, request.lifetimeSeconds()),
                TokenIssuer.userClaims(request.tokenVersion(), user.userPrincipalName()));
        // The ID token audience is always the client id, whatever the API version: that is OIDC, not Azure.
        String idToken = null;
        if (wantsIdToken(authCode, request)) {
            idToken = tokenIssuer.issueIdToken(new TokenIssuer.TokenSpec(
                    request.tenantId(), request.issuer(), appId, user.id(), user.id(), appId, scp,
                    request.tokenVersion(), null, request.lifetimeSeconds()),
                    authCode.nonce(), user.displayName(), user.userPrincipalName(), user.mail());
        }
        String refreshToken = null;
        if (wantsRefreshToken(authCode, request)) {
            boolean spa = directory.hasRedirectUri(request.directoryTenantId(), appId, "spa", authCode.redirectUri());
            String resourceScp = grant.resource() == null ? null : grant.scp();
            refreshToken = store.issueRefreshToken(new RefreshToken(request.tenantId(), request.directoryTenantId(),
                    clientId, user.id(), authCode.scope(), confidential, spa, RefreshTokenGrant.expiry(spa),
                    grant.resource(), resourceScp));
        }
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(user.id(), request.directoryTenantId()) : null;
        if (!request.v2()) {
            return responses.v1Token(new EntraResponses.V1Token(accessToken, grant.audience(),
                    grant.responseScope(), idToken, refreshToken, clientInfo));
        }
        return responses.token(accessToken, idToken, request.lifetimeSeconds(), grant.responseScope(), clientInfo,
                refreshToken);
    }

    /**
     * v2 issues a refresh token only for {@code offline_access}. v1 has no such scope, and live Entra returned a
     * {@code refresh_token} from a v1 code redemption that asked for none; Learn's v1 code flow page shows one too.
     */
    private static boolean wantsRefreshToken(AuthorizationCode authCode, TokenRequest request) {
        if (!request.v2()) {
            return true;
        }
        return Scopes.values(authCode.scope()).contains("offline_access");
    }

    /**
     * The access token's {@code aud} and {@code scp}, the {@code scope} the token response reports, and the
     * resource the grant is for when it was resolved from a {@code resource} or a v1 {@code {resource}/{permission}}
     * scope rather than from the scopes (null then). A refresh token carries that resource so its tokens keep the
     * {@code aud}.
     */
    private record AccessGrant(String audience, String scp, String responseScope, String resource) {
    }

    /**
     * A code redeemed for a {@code resource} (see {@link #tokenResource}) gets a token for it carrying the
     * {@code user_impersonation} permission, which Learn's v1 code flow page gives as the default {@code scope}.
     * Live Entra, redeeming a v1 code for {@code https://storage.azure.com}, answered {@code scope=user_impersonation}
     * at the v1 token endpoint and {@code scope=https://storage.azure.com/user_impersonation} at the v2 one, with
     * {@code scp=user_impersonation} in both tokens. Without a resource, a code redeemed at v1 is for the resource of
     * its first {@code {resource}/{permission}} scope. Any other code keeps today's audience: the client id on v2, its
     * first scope on v1.
     */
    private static AccessGrant accessGrant(AuthorizationCode authCode, TokenRequest request) {
        String resource = tokenResource(authCode, request);
        if (resource != null) {
            return resourceGrant(resource, request);
        }
        String scoped = v1PermissionScope(authCode, request);
        if (scoped != null) {
            String scopedResource = scoped.substring(0, scoped.lastIndexOf('/'));
            String permissions = permissionsOf(scopedResource, authCode.scope());
            return new AccessGrant(scopedResource, permissions, permissions, scopedResource);
        }
        return new AccessGrant(scopeAudience(authCode, request), Scopes.delegatedScopes(authCode.scope()),
                Scopes.normalize(authCode.scope()), null);
    }

    private static AccessGrant resourceGrant(String resource, TokenRequest request) {
        if (request.v2()) {
            return new AccessGrant(resource, USER_IMPERSONATION,
                    Scopes.resourceScope(resource, USER_IMPERSONATION), resource);
        }
        return new AccessGrant(resource, USER_IMPERSONATION, USER_IMPERSONATION, resource);
    }

    /**
     * The resource the token is for, or null. The v1 token endpoint takes the token request's {@code resource} first:
     * Learn requires it on one of the two v1 legs and says they must match, but live Entra answered a mismatch with a
     * token for the token request's resource, not an error. The code's own resource comes next, and is the only one
     * the v2 token endpoint uses.
     */
    private static String tokenResource(AuthorizationCode authCode, TokenRequest request) {
        if (request.v2()) {
            return authCode.resource();
        }
        String formResource = request.form().get("resource");
        if (formResource == null || formResource.isBlank()) {
            return authCode.resource();
        }
        return formResource;
    }

    /**
     * On the v1 token endpoint, the code's first scope of the form {@code {resource}/{permission}}, skipping the OIDC
     * ones; null otherwise. Live Entra
     * redeemed a v2 code for {@code [openid] https://storage.azure.com/user_impersonation} at the v1 token endpoint
     * as a token for {@code https://storage.azure.com} with {@code scp=user_impersonation}.
     */
    private static String v1PermissionScope(AuthorizationCode authCode, TokenRequest request) {
        if (request.v2()) {
            return null;
        }
        for (String value : Scopes.values(authCode.scope())) {
            if (isPermissionScope(value)) {
                return value;
            }
        }
        return null;
    }

    private static boolean isPermissionScope(String value) {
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
     * The permissions the code's scopes ask of {@code resource}, space separated and in order. A v1 token is for one
     * resource, so the scopes for other resources and the OIDC ones are left out.
     */
    private static String permissionsOf(String resource, String scope) {
        Set<String> permissions = new LinkedHashSet<>();
        for (String value : Scopes.values(scope)) {
            if (!isPermissionScope(value)) {
                continue;
            }
            int slash = value.lastIndexOf('/');
            if (!resource.equals(value.substring(0, slash))) {
                continue;
            }
            permissions.add(permissionClaim(value.substring(slash + 1)));
        }
        return String.join(" ", permissions);
    }

    /** {@code .default} names every consented permission; the emulator's resources have one, user_impersonation. */
    private static String permissionClaim(String permission) {
        if (".default".equals(permission)) {
            return USER_IMPERSONATION;
        }
        return permission;
    }

    private static String scopeAudience(AuthorizationCode authCode, TokenRequest request) {
        if (request.v2()) {
            return request.appId();
        }
        return Scopes.firstScope(authCode.scope(), request.baseUrl());
    }

    /**
     * The v1 token endpoint returns an ID token for every code: live Entra sent one with no {@code openid} in the
     * request, and Learn's v1 OpenID Connect page says the v1 endpoint ignores OIDC scopes. The v2 endpoint returns
     * one only when {@code openid} was asked for, which held live for a v1 code redeemed there too.
     */
    private static boolean wantsIdToken(AuthorizationCode authCode, TokenRequest request) {
        if (!request.v2()) {
            return true;
        }
        return Scopes.values(authCode.scope()).contains("openid");
    }

    /**
     * PKCE verification is permissive: an {@code /authorize} request that omitted
     * {@code code_challenge} skips verification here too, matching the permissive client
     * validation elsewhere in the token service.
     */
    private static boolean verifyPkce(AuthorizationCode authCode, String codeVerifier) {
        String challenge = authCode.codeChallenge();
        if (challenge == null || challenge.isBlank()) {
            return true;
        }
        if (codeVerifier == null || codeVerifier.isBlank()) {
            return false;
        }
        if (!"S256".equalsIgnoreCase(authCode.codeChallengeMethod())) {
            return codeVerifier.equals(challenge);
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            String computed = Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
            return computed.equals(challenge);
        } catch (NoSuchAlgorithmException e) {
            LOG.errorv(e, "Entra: SHA-256 is unavailable, rejecting the PKCE verifier");
            return false;
        }
    }
}
