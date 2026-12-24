package io.floci.az.services.entra;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.Optional;

/**
 * {@code grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer} with
 * {@code requested_token_use=on_behalf_of}: a middle-tier API exchanges the user token it was called
 * with for a token to a downstream API, keeping the user. The {@code assertion} must be a delegated access
 * token this emulator signed in the same tenant, issued to the calling app (its {@code aud} is the app's id or one of
 * its App ID URIs), and still valid. The new token keeps the user's {@code sub}, {@code oid},
 * {@code tid} and name, names the calling app as {@code azp}, and takes its {@code aud}, {@code scp}
 * and {@code roles} from the requested scope, as the other delegated grants do. {@code openid} adds an ID
 * token and {@code offline_access} a refresh token, which MSAL asks for on every exchange.
 */
@ApplicationScoped
public class OnBehalfOfGrant implements GrantHandler {

    static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String ON_BEHALF_OF = "on_behalf_of";

    private final TokenIssuer tokenIssuer;
    private final TokenValidator validator;
    private final EntraResponses responses;
    private final DelegatedAccess delegatedAccess;
    private final AppRoleAssignments appRoles;
    private final DirectoryReader directory;
    private final EntraStore store;
    private final EmulatorConfig config;

    @Inject
    public OnBehalfOfGrant(TokenIssuer tokenIssuer, TokenValidator validator, EntraResponses responses,
                           DelegatedAccess delegatedAccess, AppRoleAssignments appRoles, DirectoryReader directory,
                           EntraStore store, EmulatorConfig config) {
        this.tokenIssuer = tokenIssuer;
        this.validator = validator;
        this.responses = responses;
        this.delegatedAccess = delegatedAccess;
        this.appRoles = appRoles;
        this.directory = directory;
        this.store = store;
        this.config = config;
    }

    @Override
    public String grantType() {
        return GRANT_TYPE;
    }

    @Override
    public boolean requiresClientCredential() {
        return true;
    }

    @Override
    public boolean servedAtV1() {
        return false;
    }

    @Override
    public Response handle(TokenRequest request) {
        String use = request.form().get("requested_token_use");
        if (use == null || use.isBlank()) {
            return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, "requested_token_use");
        }
        if (!ON_BEHALF_OF.equals(use)) {
            // The other jwt-bearer use, a federated assertion as the client's credential, is not modelled.
            return responses.error(AadstsError.UNSUPPORTED_GRANT_TYPE, grantType() + " with requested_token_use=" + use);
        }
        if (!request.v2()) {
            return responses.error(AadstsError.UNSUPPORTED_GRANT_TYPE, grantType());
        }
        String assertion = request.form().get("assertion");
        if (assertion == null || assertion.isBlank()) {
            return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, "assertion");
        }
        if (request.scope() == null || request.scope().isBlank()) {
            return responses.error(AadstsError.MISSING_REQUIRED_PARAMETER, "scope");
        }

        Optional<TokenValidator.Rejection> rejection = validator.validate("Bearer " + assertion,
                audience -> issuedToCaller(request, audience));
        if (rejection.isPresent()) {
            return responses.error(switch (rejection.get().reason()) {
                case EXPIRED -> AadstsError.ASSERTION_EXPIRED;
                case AUDIENCE -> AadstsError.ASSERTION_AUDIENCE_MISMATCH;
                case MISSING, INVALID -> AadstsError.ASSERTION_INVALID;
            });
        }
        JsonNode claims = claimsOf(assertion);
        // An ID token has the client as its aud, so it would pass as a token issued to the caller.
        if (!TokenIssuer.isAccessToken(claims)) {
            return responses.error(AadstsError.ASSERTION_NOT_ACCESS_TOKEN);
        }
        if (!request.tenantId().equalsIgnoreCase(claims.path("tid").asString(""))) {
            return responses.error(AadstsError.ASSERTION_TENANT_MISMATCH);
        }
        // App-only tokens carry idtyp=app; a delegated token may have no scp (a .default request).
        if ("app".equals(claims.path("idtyp").asString(""))) {
            return responses.error(AadstsError.ASSERTION_APP_ONLY);
        }

        String userId = claims.path("oid").asString(claims.path("sub").asString(""));
        DirectoryUser user = directory.user(request.directoryTenantId(), userId).orElse(null);
        // Without the check, a user the password grant made up has no directory entry and is let through, as there.
        if (config.services().entra().validateUserCredentials()) {
            if (user == null) {
                return responses.error(AadstsError.ASSERTION_UNKNOWN_USER);
            }
            if (!user.accountEnabled()) {
                return responses.error(AadstsError.USER_DISABLED);
            }
            if (user.passwordChangeRequired()) {
                return responses.error(AadstsError.PASSWORD_CHANGE_REQUIRED);
            }
        }
        return exchange(request, claims, userId, user);
    }

    private Response exchange(TokenRequest request, JsonNode assertion, String userId, DirectoryUser user) {
        String subject = assertion.path("sub").asString("");
        String principalName = assertion.path("preferred_username").asString(assertion.path("upn").asString(null));
        DelegatedAccess.Claims access = delegatedAccess.resolve(request.directoryTenantId(), request.scope(),
                request.appId());
        String token = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), access.audience(), subject, userId, request.appId(),
                access.scp(), request.tokenVersion(), null, request.lifetimeSeconds()),
                TokenIssuer.withRoles(TokenIssuer.userClaims(request.tokenVersion(), principalName),
                        appRoles.userRoles(request.directoryTenantId(), access.audience(), userId)));

        String scope = Scopes.normalize(request.scope());
        String idToken = null;
        if (Scopes.values(request.scope()).contains("openid")) {
            idToken = tokenIssuer.issueIdToken(new TokenIssuer.TokenSpec(
                    request.tenantId(), request.issuer(), request.appId(), subject, userId, request.appId(), scope,
                    request.tokenVersion(), null, request.lifetimeSeconds()),
                    null, user == null ? null : user.displayName(), principalName, user == null ? null : user.mail());
        }
        String refreshToken = null;
        if (user != null && request.clientId() != null
                && Scopes.values(request.scope()).contains("offline_access")) {
            refreshToken = store.issueRefreshToken(new RefreshToken(request.tenantId(), request.directoryTenantId(),
                    request.clientId(), user.id(), request.scope(), request.clientCredentialPresent(), false,
                    RefreshTokenGrant.expiry(false)));
        }
        String clientInfo = "1".equals(request.form().get("client_info"))
                ? responses.clientInfo(userId, request.tenantId()) : null;
        return responses.token(token, idToken, request.lifetimeSeconds(), access.granted(), clientInfo, refreshToken);
    }

    /** The assertion was issued to the app presenting it: its {@code aud} is the app's id or one of its App ID URIs. */
    private boolean issuedToCaller(TokenRequest request, String audience) {
        if (audience.equalsIgnoreCase(request.appId())) {
            return true;
        }
        return directory.resourceApplication(request.directoryTenantId(), audience)
                .map(application -> request.appId().equalsIgnoreCase(application.appId())).orElse(false);
    }

    /** The claims of an assertion the validator accepted, so they are known to parse. */
    private static JsonNode claimsOf(String jwt) {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.trim().split("\\.", -1)[1]));
    }
}
