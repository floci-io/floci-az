package io.floci.az.services.entra;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.aks.AksHandler;
import io.floci.az.services.aks.AksOidcKeyProvider;
import io.floci.az.services.managedidentity.ManagedIdentityModels.UserAssignedIdentity;
import io.floci.az.services.managedidentity.ManagedIdentityStore;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies projected service-account tokens with the emulator's AKS signing key. The key is used
 * only when {@code iss} is the issuer URL of an OIDC-enabled cluster this emulator serves; any
 * other issuer is refused, and external keys are never fetched.
 */
@ApplicationScoped
public class FederatedCredentialAuthenticator {
    private static final String JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    private static final ObjectMapper JSON = CoreJackson.isoDateMapper();
    private static final Base64.Decoder URL = Base64.getUrlDecoder();
    private static final Pattern COMPACT_JWT = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final long SKEW_SECONDS = 60;

    private final ManagedIdentityStore identities;
    private final AksOidcKeyProvider keys;
    private final AksHandler clusters;

    @Inject
    public FederatedCredentialAuthenticator(ManagedIdentityStore identities, AksOidcKeyProvider keys,
                                             AksHandler clusters) {
        this.identities = identities;
        this.keys = keys;
        this.clusters = clusters;
    }

    Optional<UserAssignedIdentity> identity(String clientId) {
        return identities.findByClientId(clientId);
    }

    boolean matches(UserAssignedIdentity identity, ClientCredentials credentials) {
        if (credentials.assertionType() != null && !JWT_BEARER.equals(credentials.assertionType())) {
            return false;
        }
        JsonNode claims = verify(credentials.assertionValue());
        if (claims == null || !claims.path("iss").isString() || !claims.path("sub").isString()) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        JsonNode exp = claims.path("exp");
        JsonNode nbf = claims.path("nbf");
        if (!exp.isIntegralNumber() || !exp.canConvertToLong() || exp.asLong() <= now - SKEW_SECONDS
                || (!nbf.isMissingNode() && (!nbf.isIntegralNumber() || !nbf.canConvertToLong()
                || nbf.asLong() > now + SKEW_SECONDS))) {
            return false;
        }
        return identities.credentials(ArmResourceId.parse(identity.id()).orElseThrow()).stream()
                .anyMatch(record -> record.issuer().equals(claims.path("iss").asString())
                        && record.subject().equals(claims.path("sub").asString())
                        && matchesAudience(record.audiences(), claims.path("aud")));
    }

    private static boolean matchesAudience(List<Object> expected, JsonNode audience) {
        if (audience.isString()) return expected.contains(audience.asString());
        if (!audience.isArray()) return false;
        boolean matches = false;
        for (JsonNode item : audience) {
            if (!item.isString()) return false;
            matches |= expected.contains(item.asString());
        }
        return matches;
    }

    private JsonNode verify(String token) {
        if (token == null || !COMPACT_JWT.matcher(token).matches()) return null;
        String[] parts = token.split("\\.", -1);
        try {
            JsonNode header = JSON.readTree(URL.decode(parts[0]));
            if (!"RS256".equals(header.path("alg").asString())) return null;
            JsonNode claims = JSON.readTree(URL.decode(parts[1]));
            // The shared AKS key signs every local issuer. A token whose iss is not one of those
            // issuers is refused before that key is consulted, even when a credential names the iss.
            if (!claims.path("iss").isString() || !clusters.servesOidcIssuer(claims.path("iss").asString())) {
                return null;
            }
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(keys.publicKey());
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            return signature.verify(URL.decode(parts[2])) ? claims : null;
        } catch (GeneralSecurityException | IllegalArgumentException | JacksonException invalid) {
            return null;
        }
    }
}
