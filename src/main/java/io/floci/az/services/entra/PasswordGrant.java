package io.floci.az.services.entra;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

/**
 * {@code grant_type=password} (resource owner password credentials): a delegated token for
 * {@code username}. Directory password validation is opt-in.
 */
@ApplicationScoped
public class PasswordGrant implements GrantHandler {

    private final TokenIssuer tokenIssuer;
    private final EntraResponses responses;
    private final DirectoryReader directory;
    private final EmulatorConfig config;
    private final EntraStore store;
    private final DelegatedAccess delegatedAccess;
    private final AppRoleAssignments appRoles;

    @Inject
    public PasswordGrant(TokenIssuer tokenIssuer, EntraResponses responses, DirectoryReader directory,
                         EmulatorConfig config, EntraStore store, DelegatedAccess delegatedAccess,
                         AppRoleAssignments appRoles) {
        this.tokenIssuer = tokenIssuer;
        this.responses = responses;
        this.directory = directory;
        this.config = config;
        this.store = store;
        this.delegatedAccess = delegatedAccess;
        this.appRoles = appRoles;
    }

    @Override
    public String grantType() {
        return "password";
    }

    @Override
    public Response handle(TokenRequest request) {
        boolean enforced = config.services().entra().validateUserCredentials();
        if (enforced) {
            for (String required : new String[]{"username", "password", "client_id"}) {
                String value = "client_id".equals(required) ? request.clientId() : request.form().get(required);
                if (value == null || value.isBlank()) {
                    return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, required);
                }
            }
        }
        String username = request.form().getOrDefault("username", EntraStore.DEV_USER_UPN);
        DirectoryUser user = directory.userByPrincipalName(request.directoryTenantId(), username).orElse(null);
        if (enforced && (!request.tenantId().equals(request.directoryTenantId())
                || user == null || !directory.userPasswordMatches(request.directoryTenantId(), user.id(),
                request.form().get("password")))) {
            return responses.error(AadstsError.INVALID_USER_CREDENTIALS);
        }
        if (enforced && !user.accountEnabled()) {
            return responses.error(AadstsError.USER_DISABLED);
        }
        if (enforced && user.passwordChangeRequired()) {
            return responses.error(AadstsError.PASSWORD_CHANGE_REQUIRED);
        }
        String userOid = user == null ? TokenIssuer.deterministicGuid(username) : user.id();
        String principalName = user == null ? username : user.userPrincipalName();
        String scp = Scopes.normalize(request.scope());
        String audience;
        String accessScp;
        String granted = null;
        if (request.v2()) {
            DelegatedAccess.Claims claims = delegatedAccess.resolve(request.directoryTenantId(), request.scope(),
                    request.appId());
            audience = claims.audience();
            accessScp = claims.scp();
            granted = claims.granted();
        } else {
            audience = Scopes.firstScope(request.scope(), request.baseUrl());
            accessScp = Scopes.delegatedScopes(request.scope());
        }
        if (v1ForResource(request)) {
            scp = Scopes.USER_IMPERSONATION;
            accessScp = Scopes.USER_IMPERSONATION;
        }
        String token = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), audience, userOid, userOid, request.appId(),
                accessScp,
                request.tokenVersion(), null, request.lifetimeSeconds()),
                TokenIssuer.withRoles(TokenIssuer.userClaims(request.tokenVersion(), principalName),
                        appRoles.userRoles(request.directoryTenantId(), audience, userOid)));
        // MSAL asks for openid and client_info=1 on every password grant, and MSAL4J returns no account
        // (which azure-identity dereferences) unless the response carries both an ID token and client_info.
        String idToken = Scopes.values(request.scope()).contains("openid")
                ? tokenIssuer.issueIdToken(new TokenIssuer.TokenSpec(
                        request.tenantId(), request.issuer(), request.appId(), userOid, userOid, request.appId(),
                        scp, request.tokenVersion(), null, request.lifetimeSeconds()),
                        null, user == null ? null : user.displayName(), principalName, user == null ? null : user.mail())
                : null;
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(userOid, request.tenantId())
                : null;
        String refreshToken = null;
        if (request.v2() && user != null && request.clientId() != null
                && Scopes.values(request.scope()).contains("offline_access")) {
            refreshToken = store.issueRefreshToken(new RefreshToken(request.tenantId(), request.directoryTenantId(),
                    request.clientId(), user.id(), request.scope(), request.clientCredentialPresent(), false,
                    RefreshTokenGrant.expiry(false)));
        }
        if (!request.v2()) {
            return responses.v1Token(new EntraResponses.V1Token(token, audience, scp, idToken, refreshToken,
                    clientInfo));
        }
        return responses.token(token, idToken, request.lifetimeSeconds(), granted, clientInfo, refreshToken);
    }

    /**
     * A v1 request with a {@code resource} gets a token for it carrying {@code user_impersonation}, as the code and
     * refresh grants do; live Entra answered every v1 resource token probed that way. The v1 password grant itself
     * was not probed: the probe account needed MFA, which this grant cannot do.
     */
    private static boolean v1ForResource(TokenRequest request) {
        if (request.v2()) {
            return false;
        }
        String resource = request.form().get("resource");
        return resource != null && !resource.isBlank();
    }
}
