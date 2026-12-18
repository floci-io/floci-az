package io.floci.az.services.keyvault;

import io.floci.az.services.entra.EntraStore;
import io.floci.az.services.entra.TokenIssuer;
import io.floci.az.testing.StorageSigning;
import io.floci.az.testing.StrictKeyVaultAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
@TestProfile(StrictKeyVaultAccessProfile.class)
class KeyVaultStrictAccessTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String SECRET = "/devstoreaccount1-keyvault/secrets/s1?api-version=7.4";
    private static final String HSM_KEYS = "/devstoreaccount1-managedhsm/keys?api-version=7.4";
    private static final String VAULT_RESOURCE = "https://vault.azure.net";
    private static final String HSM_RESOURCE = "https://managedhsm.azure.net";
    private static final String VAULT_CHALLENGE = challenge(VAULT_RESOURCE);
    private static final String HSM_CHALLENGE = challenge(HSM_RESOURCE);

    @Inject
    TokenIssuer tokenIssuer;

    private static String challenge(String resource) {
        return "Bearer authorization=\"https://login.microsoftonline.com/" + TENANT + "\", resource=\"" + resource
                + "\"";
    }

    private static String tokenFor(String tenant, String resource) {
        return given().formParam("grant_type", "client_credentials")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", resource + "/.default")
                .when().post("/" + tenant + "/oauth2/v2.0/token")
                .then().statusCode(200).extract().path("access_token");
    }

    private static ValidatableResponse putSecret(String authorization) {
        return given().header("Authorization", authorization)
                .contentType("application/json")
                .body("{\"value\":\"v\"}")
                .when().put(SECRET)
                .then();
    }

    private static ValidatableResponse listHsmKeys(String authorization) {
        return given().header("Authorization", authorization)
                .when().get(HSM_KEYS)
                .then();
    }

    private static ValidatableResponse assertUnauthorized(ValidatableResponse response, String expectedChallenge) {
        return response.statusCode(401)
                .header("WWW-Authenticate", equalTo(expectedChallenge))
                .body("error.code", equalTo("Unauthorized"));
    }

    @Test
    void aVaultTokenFromTheEmulatorIsAccepted() {
        putSecret("Bearer " + StorageSigning.tokenFor(VAULT_RESOURCE))
                .statusCode(200)
                .body("value", equalTo("v"));
    }

    @Test
    void anHsmTokenIsAcceptedByTheManagedHsm() {
        listHsmKeys("Bearer " + StorageSigning.tokenFor(HSM_RESOURCE)).statusCode(200);
    }

    @Test
    void anUnsignedTokenIsUnauthorized() {
        assertUnauthorized(putSecret("Bearer fake-token"), VAULT_CHALLENGE)
                .body("error.message", equalTo("The access token is not a JSON Web Token."));
    }

    @Test
    void anEmptyBearerOrAnotherSchemeIsUnauthorized() {
        assertUnauthorized(putSecret("Bearer "), VAULT_CHALLENGE)
                .body("error.message", not(emptyString()));
        assertUnauthorized(putSecret("Basic abc"), VAULT_CHALLENGE)
                .body("error.message", equalTo("The 'Authorization' header does not carry a Bearer token."));
    }

    private String mintedVaultToken(long lifetimeSeconds) {
        return tokenIssuer.issue(new TokenIssuer.TokenSpec(TENANT, "http://localhost:4577/" + TENANT + "/",
                VAULT_RESOURCE, "sub-oid", "sub-oid", EntraStore.DEV_CLIENT_ID, null, "1.0", "app", lifetimeSeconds));
    }

    @Test
    void anExpiredTokenIsUnauthorized() {
        // The same token within its lifetime passes, so only the expiry refuses it.
        putSecret("Bearer " + mintedVaultToken(600)).statusCode(200);

        assertUnauthorized(putSecret("Bearer " + mintedVaultToken(-600)), VAULT_CHALLENGE)
                .body("error.message", startsWith("The access token expired at "));
    }

    @Test
    void aTokenForArmIsUnauthorizedWithInvalidAudience() {
        assertUnauthorized(putSecret("Bearer " + StorageSigning.tokenFor("https://management.azure.com")),
                VAULT_CHALLENGE)
                .body("error.message", startsWith(
                        "AKV10022: Invalid audience. Expected https://vault.azure.net, found: https://management.azure.com"));
    }

    @Test
    void aVaultTokenIsRefusedByTheManagedHsm() {
        assertUnauthorized(listHsmKeys("Bearer " + StorageSigning.tokenFor(VAULT_RESOURCE)), HSM_CHALLENGE)
                .body("error.message", equalTo(
                        "AKV10022: Invalid audience. Expected https://managedhsm.azure.net, found: https://vault.azure.net."));
    }

    @Test
    void aTokenFromAnotherTenantIsUnauthorizedWithInvalidIssuer() {
        String token = tokenFor(StrictKeyVaultAccessProfile.OTHER_TENANT, VAULT_RESOURCE);

        assertUnauthorized(putSecret("Bearer " + token), VAULT_CHALLENGE)
                .body("error.message", startsWith("AKV10032: Invalid issuer. Expected one of https://sts.windows.net/"
                        + TENANT + "/, found "))
                .body("error.message", containsString(StrictKeyVaultAccessProfile.OTHER_TENANT));
    }

    @Test
    void theProbeWithoutATokenIsUnchanged() {
        given().contentType("application/json")
                .body("{\"value\":\"v\"}")
                .when().put(SECRET)
                .then().statusCode(401)
                .header("WWW-Authenticate", equalTo(VAULT_CHALLENGE))
                .body(emptyString());
    }
}
