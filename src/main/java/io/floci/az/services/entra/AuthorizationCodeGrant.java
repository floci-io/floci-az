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
import java.util.Optional;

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
        String accessAudience = accessAudience(authCode, request);
        String accessToken = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), accessAudience, user.id(), user.id(), appId,
                Scopes.delegatedScopes(authCode.scope()), request.tokenVersion(), null, request.lifetimeSeconds()),
                TokenIssuer.userClaims(request.tokenVersion(), user.userPrincipalName()));
        // The ID token audience is always the client id, whatever the API version: that is OIDC, not Azure.
        String idToken = Scopes.values(authCode.scope()).contains("openid") ? tokenIssuer.issueIdToken(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), appId, user.id(), user.id(), appId, scp,
                request.tokenVersion(), null, request.lifetimeSeconds()),
                authCode.nonce(), user.displayName(), user.userPrincipalName(), user.mail()) : null;
        String refreshToken = null;
        if (request.v2() && Scopes.values(authCode.scope()).contains("offline_access")) {
            boolean spa = directory.hasRedirectUri(request.directoryTenantId(), appId, "spa", authCode.redirectUri());
            refreshToken = store.issueRefreshToken(new RefreshToken(request.tenantId(), request.directoryTenantId(),
                    clientId, user.id(), authCode.scope(), confidential, spa, RefreshTokenGrant.expiry(spa)));
        }
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(user.id(), request.directoryTenantId()) : null;
        return responses.token(accessToken, idToken, request.lifetimeSeconds(), scp, clientInfo, refreshToken);
    }

    /**
     * The access token's {@code aud}. A code from the v1 {@code /oauth2/authorize} that named a {@code resource} is
     * issued for it at either token endpoint. Otherwise v2 keeps the client id, and v1 takes the token request's
     * {@code resource} (Learn requires it on one of the two v1 legs) before the code's first scope. Learn also
     * requires the two legs' {@code resource} to match but documents no error for a mismatch, so none is modelled:
     * the code's own resource wins.
     */
    private static String accessAudience(AuthorizationCode authCode, TokenRequest request) {
        if (authCode.resource() != null) {
            return authCode.resource();
        }
        if (request.v2()) {
            return request.appId();
        }
        String formResource = request.form().get("resource");
        if (formResource == null || formResource.isBlank()) {
            return Scopes.firstScope(authCode.scope(), request.baseUrl());
        }
        return formResource;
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
