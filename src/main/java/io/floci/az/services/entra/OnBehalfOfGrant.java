package io.floci.az.services.entra;

import io.floci.az.services.entra.DirectoryReader.DirectoryUser;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * {@code grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer} with
 * {@code requested_token_use=on_behalf_of}: a middle-tier API exchanges the user token it was called
 * with for a token to a downstream API, keeping the user. The {@code assertion} must be a delegated
 * token this emulator signed, issued to the calling app (its {@code aud} is the app's id or one of
 * its App ID URIs), and still valid. The new token keeps the user's {@code sub}, {@code oid},
 * {@code tid} and name, names the calling app as {@code azp}, and takes its {@code aud}, {@code scp}
 * and {@code roles} from the requested scope, as the other delegated grants do. {@code openid} adds an ID
 * token and {@code offline_access} a refresh token, which MSAL asks for on every exchange.
 */
@ApplicationScoped
public class OnBehalfOfGrant implements GrantHandler {

    static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    private static final Logger LOG = Logger.getLogger(OnBehalfOfGrant.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String ON_BEHALF_OF = "on_behalf_of";
    /** The same allowance {@link TokenValidator} gives a token's expiry. */
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    private final TokenIssuer tokenIssuer;
    private final TokenValidator validator;
    private final EntraResponses responses;
    private final DelegatedAccess delegatedAccess;
    private final AppRoleAssignments appRoles;
    private final DirectoryReader directory;
    private final EntraStore store;

    @Inject
    public OnBehalfOfGrant(TokenIssuer tokenIssuer, TokenValidator validator, EntraResponses responses,
                           DelegatedAccess delegatedAccess, AppRoleAssignments appRoles, DirectoryReader directory,
                           EntraStore store) {
        this.tokenIssuer = tokenIssuer;
        this.validator = validator;
        this.responses = responses;
        this.delegatedAccess = delegatedAccess;
        this.appRoles = appRoles;
        this.directory = directory;
        this.store = store;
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

        Optional<JsonNode> claims = claimsOf(assertion);
        if (claims.isEmpty()) {
            return responses.error(AadstsError.ASSERTION_INVALID);
        }
        if (expired(claims.get())) {
            return responses.error(AadstsError.ASSERTION_EXPIRED);
        }
        Optional<TokenValidator.Rejection> rejection = validator.validate("Bearer " + assertion,
                audience -> issuedToCaller(request, audience));
        if (rejection.isPresent()) {
            return responses.error(rejection.get().reason() == TokenValidator.Reason.AUDIENCE
                    ? AadstsError.ASSERTION_AUDIENCE_MISMATCH : AadstsError.ASSERTION_INVALID);
        }
        // App-only tokens carry idtyp=app; a delegated token may have no scp (a .default request).
        if ("app".equals(claims.get().path("idtyp").asString(""))) {
            return responses.error(AadstsError.ASSERTION_APP_ONLY);
        }

        return exchange(request, claims.get());
    }

    private Response exchange(TokenRequest request, JsonNode assertion) {
        String subject = assertion.path("sub").asString("");
        String userId = assertion.path("oid").asString(subject);
        String principalName = assertion.path("preferred_username").asString(assertion.path("upn").asString(null));
        DelegatedAccess.Claims access = delegatedAccess.resolve(request.directoryTenantId(), request.scope(),
                request.appId());
        String token = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), access.audience(), subject, userId, request.appId(),
                access.scp(), request.tokenVersion(), null, request.lifetimeSeconds()),
                TokenIssuer.withRoles(TokenIssuer.userClaims(request.tokenVersion(), principalName),
                        appRoles.userRoles(request.directoryTenantId(), access.audience(), userId)));

        String scope = Scopes.normalize(request.scope());
        DirectoryUser user = directory.user(request.directoryTenantId(), userId).orElse(null);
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
        return responses.token(token, idToken, request.lifetimeSeconds(), scope, clientInfo, refreshToken);
    }

    /** The assertion was issued to the app presenting it: its {@code aud} is the app's id or one of its App ID URIs. */
    private boolean issuedToCaller(TokenRequest request, String audience) {
        if (audience.equalsIgnoreCase(request.appId())) {
            return true;
        }
        return directory.resourceApplication(request.directoryTenantId(), audience)
                .map(application -> request.appId().equalsIgnoreCase(application.appId())).orElse(false);
    }

    private static boolean expired(JsonNode claims) {
        if (!claims.path("exp").isNumber()) {
            return false;
        }
        return Instant.now().isAfter(Instant.ofEpochSecond(claims.path("exp").asLong()).plus(CLOCK_SKEW));
    }

    /** The assertion's claims, or empty when it is not a JWT at all; the signature is checked by the validator. */
    private static Optional<JsonNode> claimsOf(String jwt) {
        String[] parts = jwt.split("\\.", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1])));
        } catch (IllegalArgumentException | JacksonException expected) {
            LOG.debugv("Entra: an on-behalf-of assertion is not a JWT: {0}", expected.getMessage());
            return Optional.empty();
        }
    }
}
