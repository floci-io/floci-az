package io.floci.az.services.keyvault;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.MediaTypes;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.services.entra.IssuerFactory;
import io.floci.az.services.entra.TokenIssuer;
import io.floci.az.services.entra.TokenValidator;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@code parity-overrides.strict-keyvault-access} for the Key Vault and Managed HSM data planes: the token check
 * Key Vault makes before any operation runs. A request passes with a Bearer token this emulator's Entra signed,
 * still within its lifetime, issued for the vault's (or managed HSM's) resource in the request's cloud or the one its
 * challenge names, and naming the vault's tenant. Every refusal is the 401 real Key Vault answers: an
 * {@code Unauthorized} error and the same challenge as the bodiless probe, so an SDK retries once and then surfaces
 * the failure.
 *
 * <p>Authentication only: a valid token still reaches every operation, whatever the vault's access policies or
 * role assignments say. Without the switch every request passes, as before.
 */
@ApplicationScoped
public class KeyVaultAccessGate {

    private static final Logger LOG = Logger.getLogger(KeyVaultAccessGate.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String LOGIN_AUTHORITY = "https://login.microsoftonline.com/";
    private static final String ISSUER_BASE = "https://sts.windows.net";
    private static final String ISSUER_AUTHORITY = ISSUER_BASE + "/";
    private static final String INTERNAL_APP_ID = TokenIssuer.deterministicGuid("floci-az-internal-key-vault-reader");
    private static final long INTERNAL_TOKEN_SECONDS = 300;

    private final EmulatorConfig config;
    private final TokenValidator tokenValidator;
    private final KeyVaultArmService armService;
    private final TokenIssuer tokenIssuer;
    private final IssuerFactory issuerFactory;

    @Inject
    public KeyVaultAccessGate(EmulatorConfig config, TokenValidator tokenValidator, KeyVaultArmService armService,
                              TokenIssuer tokenIssuer, IssuerFactory issuerFactory) {
        this.config = config;
        this.tokenValidator = tokenValidator;
        this.armService = armService;
        this.tokenIssuer = tokenIssuer;
        this.issuerFactory = issuerFactory;
    }

    /**
     * The {@code Authorization} value of a read floci-az makes itself from {@code vault} in {@code cloud}, such as a
     * template deployment's parameter reference: a token of the vault's own tenant and audience, so it passes the same
     * check as a client's. The ARM token of the caller it reads for is never a vault token.
     */
    public String internalAuthorization(CloudProfile cloud, String vault) {
        String tenant = armService.dataPlaneTenant(vault, false);
        return "Bearer " + tokenIssuer.issue(new TokenIssuer.TokenSpec(tenant,
                issuerFactory.issuer(ISSUER_BASE, tenant, false), KeyVaultAudiences.resource(cloud, false),
                INTERNAL_APP_ID, INTERNAL_APP_ID, INTERNAL_APP_ID, null, "1.0", "app", INTERNAL_TOKEN_SECONDS));
    }

    /**
     * The {@code WWW-Authenticate} value for {@code account}: the vault's own tenant as the authority and the
     * resource {@link KeyVaultAudiences#challengeResource} gives, which the gate accepts tokens for.
     */
    public String challenge(AzureRequest request, String account, boolean hsm) {
        String resource = KeyVaultAudiences.challengeResource(request,
                KeyVaultAudiences.cloudOf(request, config.cloud().defaultCloud()), hsm);
        return "Bearer authorization=\"" + LOGIN_AUTHORITY + armService.dataPlaneTenant(account, hsm) + "\", "
                + "resource=\"" + resource + "\"";
    }

    /** The 401 for a request whose token Key Vault would refuse, or empty when the switch is off or it passes. */
    public Optional<Response> refusal(AzureRequest request, String account, boolean hsm) {
        if (!config.strictKeyVaultAccess()) {
            return Optional.empty();
        }
        Optional<String> reason = tokenRefusal(request, account, hsm);
        if (reason.isEmpty()) {
            return Optional.empty();
        }
        // The body reads as Key Vault's; the log is where the emulator says which switch refused it.
        LOG.infov("Refused Key Vault request {0} {1}: {2} (floci-az.parity-overrides.strict-keyvault-access is on)",
                request.method(), request.resourcePath(), reason.get());
        return Optional.of(unauthorized(request, account, hsm, reason.get()));
    }

    private Optional<String> tokenRefusal(AzureRequest request, String account, boolean hsm) {
        String authorization = request.headers().getHeaderString("Authorization");
        CloudProfile cloud = KeyVaultAudiences.cloudOf(request, config.cloud().defaultCloud());
        Optional<TokenValidator.Rejection> rejection = tokenValidator.validate(authorization,
                audience -> KeyVaultAudiences.accepts(request, cloud, hsm, audience));
        Map<String, String> claims = BearerClaims.parse(authorization).claims();
        if (rejection.isPresent() && rejection.get().reason() == TokenValidator.Reason.AUDIENCE) {
            return Optional.of("AKV10022: Invalid audience. Expected "
                    + KeyVaultAudiences.challengeResource(request, cloud, hsm) + ", found: "
                    + claims.getOrDefault("aud", "") + ".");
        }
        if (rejection.isPresent()) {
            return Optional.of(rejection.get().message());
        }
        String expectedTenant = armService.dataPlaneTenant(account, hsm);
        if (!expectedTenant.equalsIgnoreCase(claims.getOrDefault("tid", ""))) {
            return Optional.of("AKV10032: Invalid issuer. Expected one of " + ISSUER_AUTHORITY + expectedTenant
                    + "/, found " + claims.getOrDefault("iss", "") + ".");
        }
        return Optional.empty();
    }

    private Response unauthorized(AzureRequest request, String account, boolean hsm, String message) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", "Unauthorized");
        detail.put("message", message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", detail);
        return Response.status(401)
                .header("WWW-Authenticate", challenge(request, account, hsm))
                .entity(MAPPER.writeValueAsString(body))
                .type(MediaTypes.APPLICATION_JSON_UTF8)
                .build();
    }
}
