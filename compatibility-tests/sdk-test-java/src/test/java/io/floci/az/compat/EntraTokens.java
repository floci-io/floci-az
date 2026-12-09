package io.floci.az.compat;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.identity.ClientSecretCredentialBuilder;

import java.time.Duration;

/**
 * Real access tokens from floci Entra's built-in dev tenant and app, for tests that call ARM or a storage operation
 * Azure authorizes only with Microsoft Entra ID. At {@code parity: strict} the emulator checks those tokens, so a
 * made-up string is refused just as Azure would refuse it.
 */
final class EntraTokens {

    static final String TENANT = "00000000-0000-0000-0000-000000000002";
    static final String CLIENT_ID = "11111111-1111-1111-1111-111111111111";
    static final String CLIENT_SECRET = "floci-az-dev-secret";

    static final String ARM_SCOPE = "https://management.azure.com/.default";

    private EntraTokens() {
    }

    /** A client-secret credential against the emulator's token endpoint. */
    static TokenCredential credential() {
        return new ClientSecretCredentialBuilder()
                .tenantId(TENANT)
                .clientId(CLIENT_ID)
                .clientSecret(CLIENT_SECRET)
                .authorityHost(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .disableInstanceDiscovery()
                .addPolicy(new EmulatorConfig.ForceHttpPolicy())
                .build();
    }

    /** An {@code Authorization} header value carrying a token for {@code scope}. */
    static String bearer(String scope) {
        AccessToken token = credential().getToken(new TokenRequestContext().addScopes(scope))
                .block(Duration.ofSeconds(30));
        if (token == null) {
            throw new IllegalStateException("floci Entra returned no token for " + scope);
        }
        return "Bearer " + token.getToken();
    }
}
