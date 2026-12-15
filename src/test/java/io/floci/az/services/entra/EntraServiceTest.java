package io.floci.az.services.entra;

import io.floci.az.core.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class EntraServiceTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";

    @Test
    void discoveryDocumentExposesEndpoints() {
        given()
          .when().get("/{tenant}/v2.0/.well-known/openid-configuration", TENANT)
          .then()
            .statusCode(200)
            .body("issuer", endsWith("/" + TENANT + "/v2.0"))
            .body("token_endpoint", endsWith("/" + TENANT + "/oauth2/v2.0/token"))
            .body("jwks_uri", endsWith("/" + TENANT + "/discovery/v2.0/keys"))
            .body("id_token_signing_alg_values_supported", hasItem("RS256"))
            .body("grant_types_supported", hasItems("client_credentials", "password"));
    }

    @Test
    void jwksExposesRsaSigningKey() {
        given()
          .when().get("/{tenant}/discovery/v2.0/keys", TENANT)
          .then()
            .statusCode(200)
            .body("keys[0].kty", is("RSA"))
            .body("keys[0].use", is("sig"))
            .body("keys[0].alg", is("RS256"))
            .body("keys[0].kid", not(emptyOrNullString()))
            .body("keys[0].n", not(emptyOrNullString()))
            .body("keys[0].e", not(emptyOrNullString()))
            // self-signed cert chain + thumbprint, as real Entra JWKS entries carry
            .body("keys[0].x5c[0]", not(emptyOrNullString()))
            .body("keys[0].x5t", not(emptyOrNullString()));
    }

    @Test
    void clientCredentialsGrantReturnsSignedToken() {
        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "client_credentials")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
          .formParam("scope", "api://resource/.default")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(200)
            .body("token_type", is("Bearer"))
            .body("expires_in", is(3599))
            .body("ext_expires_in", is(3599))
            // signed JWT: three base64url segments
            .body("access_token", matchesPattern("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"));
    }

    @Test
    void passwordGrantReturnsScopedToken() {
        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "password")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("username", "dev-user@floci-az.local")
          .formParam("password", "whatever")
          .formParam("scope", "openid api://resource/user_impersonation")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(200)
            .body("token_type", is("Bearer"))
            .body("scope", is("api://resource/user_impersonation"))
            .body("access_token", not(emptyOrNullString()));
    }

    @Test
    void passwordGrantReturnsAnIdTokenAndClientInfoForMsal() throws Exception {
        String clientInfo = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "password")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("username", "dev-user@floci-az.local")
          .formParam("password", "whatever")
          .formParam("scope", "api://resource/user_impersonation openid profile offline_access")
          .formParam("client_info", "1")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(200)
            .body("id_token", matchesPattern("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*"))
            .extract().path("client_info");

        JsonNode info = JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(clientInfo));
        assertEquals(TENANT, info.path("utid").asString());
        assertFalse(info.path("uid").asString().isBlank());
    }

    @Test
    void unsupportedGrantReturnsOauthError() {
        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
          .formParam("device_code", "abc")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("unsupported_grant_type"))
            // Azure-shaped error: discrete codes + diagnostics MSAL/azure-identity parse
            .body("error_codes", hasItem(70003))
            .body("trace_id", not(emptyOrNullString()))
            .body("correlation_id", not(emptyOrNullString()))
            .body("error_description", containsString("AADSTS70003"))
            .body("error_uri", is("https://login.microsoftonline.com/error?code=70003"));
    }

    @Test
    void authorizeEndpointRequiresRedirectUri() {
        // Also pins down that the routing filter recognizes the path as Entra (JSON oauth error)
        // rather than misreading {tenant} as a storage account name.
        given()
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
          .then()
            .statusCode(400)
            .contentType("application/json")
            .body("error", is("invalid_request"));
    }

    @Test
    void authorizeAutoApprovesAndRedirectsWithCode() {
        given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .queryParam("state", "xyz")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
          .then()
            .statusCode(302)
            .header("Location", allOf(startsWith("https://app.local/callback?"), containsString("state=xyz")));
    }

    @Test
    void v1AuthorizeIsServedByEntraNotReadAsAStorageAccount() {
        given()
          .when().get("/{tenant}/oauth2/authorize", TENANT)
          .then()
            .statusCode(400)
            .contentType("application/json")
            .body("error", is("invalid_request"));
    }

    @Test
    void v1AuthorizeRedirectsWithCodeStateAndSessionState() {
        String location = v1Authorize("https://storage.azure.com", null).header("Location");

        assertThat(location, startsWith("https://app.local/callback?code="));
        assertEquals("xyz", queryParam(location, "state"));
        assertThat(queryParam(location, "session_state"),
                matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
    }

    @Test
    void v2AuthorizeRedirectCarriesSessionStateToo() {
        String location = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("state", "xyz")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
          .then().statusCode(302).extract().header("Location");

        assertThat(queryParam(location, "session_state"),
                matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
    }

    @Test
    void aV1CodeIsRedeemedForItsResourceAtTheV1TokenEndpoint() throws Exception {
        String code = codeOf(v1Authorize("https://storage.azure.com", null));

        Response token = redeem(code, "/{tenant}/oauth2/token", null);

        token.then().statusCode(200).body("access_token", not(emptyOrNullString()))
            .body("scope", is("user_impersonation"));
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://storage.azure.com", claims.get("aud"));
        assertEquals("1.0", claims.get("ver"));
        assertEquals("user_impersonation", claims.get("scp"));
    }

    @Test
    void aV1CodeIsRedeemedForItsResourceAtTheV2TokenEndpointToo() throws Exception {
        String code = codeOf(v1Authorize("https://storage.azure.com", null));

        Response token = redeem(code, "/{tenant}/oauth2/v2.0/token", null);

        token.then().statusCode(200)
            .body("scope", is("https://storage.azure.com/user_impersonation"))
            .body("id_token", nullValue());
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://storage.azure.com", claims.get("aud"));
        assertEquals("user_impersonation", claims.get("scp"));
    }

    @Test
    void aV1CodeWithoutAResourceTakesTheTokenRequestsResource() throws Exception {
        String code = codeOf(v1Authorize(null, null));

        Response token = redeem(code, "/{tenant}/oauth2/token", "https://vault.azure.net");

        token.then().statusCode(200);
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://vault.azure.net", claims.get("aud"));
    }

    @Test
    void theV1TokenRequestsResourceWinsOverADifferentOneOnTheCode() throws Exception {
        String code = codeOf(v1Authorize("https://storage.azure.com", null));

        Response token = redeem(code, "/{tenant}/oauth2/token", "https://vault.azure.net");

        token.then().statusCode(200);
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://vault.azure.net", claims.get("aud"));
    }

    @Test
    void theV1TokenEndpointReturnsAnIdTokenWithoutOpenid() throws Exception {
        Response token = redeem(codeOf(v1Authorize("https://storage.azure.com", null)), "/{tenant}/oauth2/token", null);

        token.then().statusCode(200).body("id_token", not(emptyOrNullString()));
        assertEquals(EntraStore.DEV_CLIENT_ID, decodeJwtClaims(token.jsonPath().getString("id_token")).get("aud"));
    }

    @Test
    void theV2TokenEndpointReturnsAnIdTokenForAV1CodeOnlyWithOpenid() {
        redeem(codeOf(v1Authorize("https://storage.azure.com", "openid")), "/{tenant}/oauth2/v2.0/token", null)
            .then().statusCode(200).body("id_token", not(emptyOrNullString()));
    }

    @Test
    void aV2ScopeCodeKeepsTheClientIdAudience() throws Exception {
        String code = codeOf(v2Authorize("https://storage.azure.com/user_impersonation"));

        Response token = redeem(code, "/{tenant}/oauth2/v2.0/token", null);

        token.then().statusCode(200);
        assertEquals(EntraStore.DEV_CLIENT_ID, decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    @Test
    void aV2AuthorizeIgnoresAResourceParameter() throws Exception {
        String location = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("scope", "https://storage.azure.com/user_impersonation")
          .queryParam("resource", "https://vault.azure.net")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
          .then().statusCode(302).extract().header("Location");

        Response token = redeem(queryParam(location, "code"), "/{tenant}/oauth2/v2.0/token", null);

        token.then().statusCode(200);
        assertEquals(EntraStore.DEV_CLIENT_ID, decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    @Test
    void aBlankV1ResourceCountsAsNone() throws Exception {
        String code = codeOf(v1Authorize("", null));

        Response token = redeem(code, "/{tenant}/oauth2/token", "https://vault.azure.net");

        token.then().statusCode(200);
        assertEquals("https://vault.azure.net", decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    @Test
    void aV1CodeWithNoResourceOnEitherLegIsASignIn() throws Exception {
        // Live Entra answered a v1 code for openid User.Read, redeemed with no resource, with an opaque access token
        // and no resource, scope or not_before in the response.
        String code = codeOf(v1Authorize(null, "openid User.Read"));

        Response token = redeem(code, "/{tenant}/oauth2/token", null);

        token.then().statusCode(200)
            .body("$", not(hasKey("resource")))
            .body("$", not(hasKey("scope")))
            .body("$", not(hasKey("not_before")))
            .body("id_token", not(emptyOrNullString()));
        assertEquals(EntraStore.DEV_CLIENT_ID,
                decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    @Test
    void aV1FragmentRedirectCarriesSessionStateInTheFragment() {
        String location = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_mode", "fragment")
          .queryParam("resource", "https://storage.azure.com")
          .queryParam("state", "xyz")
          .when().get("/{tenant}/oauth2/authorize", TENANT)
          .then().statusCode(302).extract().header("Location");

        assertThat(location, matchesPattern("https://app\\.local/callback#code=[^&]+&state=xyz&session_state=[0-9a-f-]{36}"));
    }

    @Test
    void aV2CodeRedeemedAtTheV1TokenEndpointIsForItsScopesResource() throws Exception {
        String code = codeOf(v2Authorize("openid https://storage.azure.com/user_impersonation"));

        Response token = redeem(code, "/{tenant}/oauth2/token", null);

        token.then().statusCode(200).body("scope", is("user_impersonation"))
            .body("id_token", not(emptyOrNullString()));
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://storage.azure.com", claims.get("aud"));
        assertEquals("user_impersonation", claims.get("scp"));
    }

    @Test
    void aV2CodeRedeemedAtV1KeepsEveryPermissionOfThatResourceOnly() throws Exception {
        String code = codeOf(v2Authorize("openid https://graph.microsoft.com/User.Read "
                + "https://storage.azure.com/user_impersonation https://graph.microsoft.com/Mail.Read"));

        Response token = redeem(code, "/{tenant}/oauth2/token", null);

        token.then().statusCode(200).body("scope", is("User.Read Mail.Read"));
        Map<?, ?> claims = decodeJwtClaims(token.jsonPath().getString("access_token"));
        assertEquals("https://graph.microsoft.com", claims.get("aud"));
        assertEquals("User.Read Mail.Read", claims.get("scp"));
    }

    @Test
    void aV2DefaultScopeCodeRedeemedAtV1GetsUserImpersonation() throws Exception {
        String code = codeOf(v2Authorize("https://storage.azure.com/.default"));

        Response token = redeem(code, "/{tenant}/oauth2/token", null);

        token.then().statusCode(200).body("scope", is("user_impersonation"));
        assertEquals("https://storage.azure.com", decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    @Test
    void aV1TokenRequestsResourceWinsOverAV2CodesScope() throws Exception {
        String code = codeOf(v2Authorize("https://storage.azure.com/user_impersonation"));

        Response token = redeem(code, "/{tenant}/oauth2/token", "https://vault.azure.net");

        token.then().statusCode(200);
        assertEquals("https://vault.azure.net", decodeJwtClaims(token.jsonPath().getString("access_token")).get("aud"));
    }

    private static Response v1Authorize(String resource, String scope) {
        RequestSpecification request = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .queryParam("state", "xyz");
        if (resource != null) {
            request.queryParam("resource", resource);
        }
        if (scope != null) {
            request.queryParam("scope", scope);
        }
        Response response = request.when().get("/{tenant}/oauth2/authorize", TENANT);
        response.then().statusCode(302);
        return response;
    }

    private static Response v2Authorize(String scope) {
        Response response = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .queryParam("scope", scope)
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        response.then().statusCode(302);
        return response;
    }

    private static String codeOf(Response authorize) {
        return queryParam(authorize.header("Location"), "code");
    }

    private static Response redeem(String code, String tokenPath, String resource) {
        RequestSpecification request = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code);
        if (resource != null) {
            request.formParam("resource", resource);
        }
        return request.when().post(tokenPath, TENANT);
    }

    @Test
    void authorizationCodeGrantExchangesForAccessAndIdTokenWithPkce() throws Exception {
        String verifier = "test-code-verifier-1234567890-abcdefghijklmnop";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));

        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .queryParam("nonce", "nonce-123")
          .queryParam("scope", "openid")
          .queryParam("code_challenge", challenge)
          .queryParam("code_challenge_method", "S256")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        Response token = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .formParam("code_verifier", verifier)
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT);

        token.then()
            .statusCode(200)
            .body("access_token", not(emptyOrNullString()))
            .body("id_token", not(emptyOrNullString()));

        Map<?, ?> idClaims = decodeJwtClaims(token.jsonPath().getString("id_token"));
        assertEquals("nonce-123", idClaims.get("nonce"));
        assertEquals(EntraStore.DEV_CLIENT_ID, idClaims.get("aud"), "id_token audience must be the client id");
        assertEquals(EntraStore.DEV_USER_UPN, idClaims.get("preferred_username"));
    }

    @Test
    void authorizeEndpointRequiresClientId() {
        given()
          .queryParam("redirect_uri", "https://app.local/callback")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("invalid_request"));
    }

    @Test
    void authorizationCodeGrantRejectsWrongVerifier() throws Exception {
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest("correct-verifier".getBytes(StandardCharsets.US_ASCII)));

        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .queryParam("code_challenge", challenge)
          .queryParam("code_challenge_method", "S256")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .formParam("code_verifier", "wrong-verifier")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("invalid_grant"));
    }

    @Test
    void clientCredentialsGrantTakesTheClientIdFromHttpBasic() throws Exception {
        String clientId = "22222222-2222-2222-2222-222222222222";

        Response token = given()
          .contentType("application/x-www-form-urlencoded")
          .header("Authorization", basic(clientId, "any-secret"))
          .formParam("grant_type", "client_credentials")
          .formParam("scope", "api://resource/.default")
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT);

        token.then().statusCode(200);
        assertEquals(clientId, decodeJwtClaims(token.jsonPath().getString("access_token")).get("azp"),
                "the token must be issued to the client named in the Basic header, not the dev client");
    }

    @Test
    void authorizationCodeGrantAcceptsTheClientIdFromHttpBasic() {
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .header("Authorization", basic(EntraStore.DEV_CLIENT_ID, EntraStore.DEV_CLIENT_SECRET))
          .formParam("grant_type", "authorization_code")
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(200)
            .body("access_token", not(emptyOrNullString()));
    }

    @Test
    void aBasicHeaderThatDoesNotDecodeNamesNoClient() {
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .header("Authorization", "Basic not*base64")
          .formParam("grant_type", "authorization_code")
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("invalid_grant"));
    }

    @Test
    void authorizationCodeGrantRejectsOmittedClientId() {
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("invalid_grant"));
    }

    @Test
    void authorizationCodeGrantRejectsOmittedRedirectUri() {
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("code", code)
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(400)
            .body("error", is("invalid_grant"));
    }

    @Test
    void authorizationCodeGrantRejectsCrossTenantRedemption() {
        String otherTenant = "00000000-0000-0000-0000-0000000000ff";
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", "https://app.local/callback")
          .queryParam("response_type", "code")
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        String code = queryParam(authorize.header("Location"), "code");

        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("redirect_uri", "https://app.local/callback")
          .formParam("code", code)
          .when().post("/{tenant}/oauth2/v2.0/token", otherTenant)
          .then()
            .statusCode(400)
            .body("error", is("invalid_grant"));
    }

    private static String queryParam(String url, String name) {
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (pair.substring(0, eq).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("query param not found: " + name);
    }

    private static String basic(String clientId, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (clientId + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<?, ?> decodeJwtClaims(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        return JacksonConfig.jsonMapper().readValue(Base64.getUrlDecoder().decode(parts[1]), Map.class);
    }

    @Test
    void commonTenantAliasResolvesToDefaultTenant() {
        given()
          .when().get("/common/v2.0/.well-known/openid-configuration")
          .then()
            .statusCode(200)
            .body("issuer", endsWith("/common/v2.0"));
    }
}
