package io.floci.az.services.entra;

import io.floci.az.core.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The v1 token endpoint's response shape. Live Entra, redeeming a code at {@code /{tenant}/oauth2/token} for the
 * Azure CLI public client, answered with {@code access_token, expires_in, expires_on, ext_expires_in, id_token,
 * not_before, refresh_token, resource, scope, token_type}, {@code expires_in} as a JSON string, and a refresh token
 * although no {@code offline_access} was asked for. The v2 endpoint answered with {@code access_token, expires_in}
 * (a number){@code , ext_expires_in, scope, token_type}.
 */
@QuarkusTest
class EntraV1TokenResponseTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String V1_TOKEN = "/{tenant}/oauth2/token";
    private static final String V2_TOKEN = "/{tenant}/oauth2/v2.0/token";
    private static final String REDIRECT = "https://app.local/callback";
    private static final String STORAGE = "https://storage.azure.com";
    private static final String VAULT = "https://vault.azure.net";

    @Test
    void aV1CodeRedemptionHasTheLiveV1Shape() throws Exception {
        Response token = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN);

        token.then().statusCode(200)
            .body("token_type", is("Bearer"))
            .body("resource", is(STORAGE))
            .body("scope", is("user_impersonation"))
            .body("id_token", not(emptyOrNullString()))
            .body("refresh_token", not(emptyOrNullString()));
        Map<?, ?> body = body(token);
        assertEquals(new TreeSet<>(List.of("access_token", "expires_in", "expires_on", "ext_expires_in", "id_token",
                "not_before", "refresh_token", "resource", "scope", "token_type")), new TreeSet<>(body.keySet()));
        assertTimesMatchTheAccessToken(body);
    }

    @Test
    void aV2CodeRedeemedAtV1GetsARefreshTokenWithoutOfflineAccess() {
        Response token = redeem(codeOf(v2Authorize("openid " + STORAGE + "/user_impersonation")), V1_TOKEN);

        token.then().statusCode(200)
            .body("resource", is(STORAGE))
            .body("refresh_token", not(emptyOrNullString()));
    }

    @Test
    void theV2CodeRedemptionShapeIsUnchanged() {
        Response token = redeem(codeOf(v2Authorize("openid api://resource/read")), V2_TOKEN);

        token.then().statusCode(200);
        Map<?, ?> body = body(token);
        assertEquals(Set.of("access_token", "expires_in", "ext_expires_in", "id_token", "scope", "token_type"),
                body.keySet());
        assertInstanceOf(Integer.class, body.get("expires_in"));
        assertInstanceOf(Integer.class, body.get("ext_expires_in"));
    }

    @Test
    void v1ClientCredentialsHasTheV1ShapeWithoutScope() throws Exception {
        Response token = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "client_credentials")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("client_secret", "any")
          .formParam("resource", VAULT)
          .when().post(V1_TOKEN, TENANT);

        token.then().statusCode(200).body("resource", is(VAULT));
        Map<?, ?> body = body(token);
        assertEquals(new TreeSet<>(List.of("access_token", "expires_in", "expires_on", "ext_expires_in",
                "not_before", "resource", "token_type")), new TreeSet<>(body.keySet()));
        assertTimesMatchTheAccessToken(body);
        assertEquals(VAULT, claims(token).get("aud"));
    }

    @Test
    void v2ClientCredentialsShapeIsUnchanged() {
        Response token = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "client_credentials")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("client_secret", "any")
          .formParam("scope", VAULT + "/.default")
          .when().post(V2_TOKEN, TENANT);

        token.then().statusCode(200);
        Map<?, ?> body = body(token);
        assertEquals(Set.of("access_token", "expires_in", "ext_expires_in", "token_type"), body.keySet());
        assertInstanceOf(Integer.class, body.get("expires_in"));
    }

    @Test
    void v1PasswordHasTheV1Shape() throws Exception {
        Response token = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "password")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("username", "v1-shape@floci.local")
          .formParam("password", "any")
          .formParam("resource", VAULT)
          .when().post(V1_TOKEN, TENANT);

        token.then().statusCode(200)
            .body("resource", is(VAULT))
            .body("token_type", is("Bearer"));
        Map<?, ?> body = body(token);
        assertTimesMatchTheAccessToken(body);
        assertEquals(VAULT, claims(token).get("aud"));
    }

    @Test
    void aV1RefreshTokenIsRedeemedAtV1ForTheCodesResource() throws Exception {
        String refresh = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = refresh(refresh, V1_TOKEN, null);

        token.then().statusCode(200)
            .body("resource", is(STORAGE))
            .body("scope", is("user_impersonation"))
            .body("refresh_token", not(emptyOrNullString()));
        assertTimesMatchTheAccessToken(body(token));
        Map<?, ?> claims = claims(token);
        assertEquals(STORAGE, claims.get("aud"));
        assertEquals("user_impersonation", claims.get("scp"));
        assertEquals("1.0", claims.get("ver"));
        assertNotEquals(refresh, token.jsonPath().getString("refresh_token"));
    }

    @Test
    void aV1RefreshTakesTheRequestsResource() throws Exception {
        String refresh = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = refresh(refresh, V1_TOKEN, VAULT);

        token.then().statusCode(200).body("resource", is(VAULT));
        assertEquals(VAULT, claims(token).get("aud"));
    }

    @Test
    void theRenewedRefreshTokenKeepsTheResource() throws Exception {
        String first = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");
        String second = refresh(first, V1_TOKEN, VAULT).jsonPath().getString("refresh_token");

        Response token = refresh(second, V1_TOKEN, null);

        token.then().statusCode(200).body("resource", is(STORAGE));
        assertEquals(STORAGE, claims(token).get("aud"));
    }

    @Test
    void aV1ResourceRefreshTokenRedeemedAtV2KeepsTheResource() throws Exception {
        String refresh = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = refresh(refresh, V2_TOKEN, null);

        token.then().statusCode(200)
            .body("scope", is(STORAGE + "/user_impersonation"));
        Map<?, ?> body = body(token);
        assertEquals(Set.of("access_token", "expires_in", "ext_expires_in", "refresh_token", "scope", "token_type"),
                body.keySet());
        assertInstanceOf(Integer.class, body.get("expires_in"));
        Map<?, ?> claims = claims(token);
        assertEquals(STORAGE, claims.get("aud"));
        assertEquals("2.0", claims.get("ver"));
    }

    @Test
    void aScopeOnlyV1CodeRefreshesForTheClientAsBefore() throws Exception {
        String code = codeOf(v2Authorize("openid User.Read"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response v1 = refresh(refresh, V1_TOKEN, null);
        v1.then().statusCode(200).body("scope", is("User.Read"));
        assertEquals(EntraStore.DEV_CLIENT_ID, claims(v1).get("aud"));

        Response v2 = refresh(v1.jsonPath().getString("refresh_token"), V2_TOKEN, null);
        v2.then().statusCode(200).body("scope", is("User.Read"));
        assertEquals(EntraStore.DEV_CLIENT_ID, claims(v2).get("aud"));
    }

    @Test
    void aRefreshAtV2NamesEveryPermissionOfAV1ScopedCode() throws Exception {
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = refresh(refresh, V2_TOKEN, null);

        token.then().statusCode(200).body("scope", is("api://res/read api://res/write"));
        Map<?, ?> claims = claims(token);
        assertEquals("api://res", claims.get("aud"));
        assertEquals("read write", claims.get("scp"));
    }

    @Test
    void theV1DiscoveryDocumentAdvertisesTheV1EndpointsAndIssuer() {
        given()
          .when().get("/{tenant}/.well-known/openid-configuration", TENANT)
          .then()
            .statusCode(200)
            .body("issuer", endsWith("/" + TENANT + "/"))
            .body("authorization_endpoint", endsWith("/" + TENANT + "/oauth2/authorize"))
            .body("token_endpoint", endsWith("/" + TENANT + "/oauth2/token"))
            .body("end_session_endpoint", endsWith("/" + TENANT + "/oauth2/logout"));
    }

    @Test
    void theV1DiscoveryIssuerIsTheV1TokensIssuer() throws Exception {
        String issuer = given().when().get("/{tenant}/.well-known/openid-configuration", TENANT)
            .then().statusCode(200).extract().path("issuer");

        Response token = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN);

        assertEquals(issuer, claims(token).get("iss"));
    }

    private static void assertTimesMatchTheAccessToken(Map<?, ?> body) throws Exception {
        Map<?, ?> claims = decodeJwtClaims((String) body.get("access_token"));
        long exp = ((Number) claims.get("exp")).longValue();
        long nbf = ((Number) claims.get("nbf")).longValue();
        assertEquals(Long.toString(exp), body.get("expires_on"));
        assertEquals(Long.toString(nbf), body.get("not_before"));
        assertEquals(Long.toString(exp - nbf), body.get("expires_in"));
        assertEquals(Long.toString(exp - nbf), body.get("ext_expires_in"));
    }

    private static Response v1Authorize(String resource) {
        Response response = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", REDIRECT)
          .queryParam("response_type", "code")
          .queryParam("resource", resource)
          .when().get("/{tenant}/oauth2/authorize", TENANT);
        response.then().statusCode(302);
        return response;
    }

    private static Response v2Authorize(String scope) {
        Response response = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", REDIRECT)
          .queryParam("response_type", "code")
          .queryParam("scope", scope)
          .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT);
        response.then().statusCode(302);
        return response;
    }

    private static String codeOf(Response authorize) {
        for (String pair : URI.create(authorize.header("Location")).getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (pair.substring(0, eq).equals("code")) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("no code on the redirect");
    }

    private static Response redeem(String code, String tokenPath) {
        return given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "authorization_code")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("redirect_uri", REDIRECT)
          .formParam("code", code)
          .when().post(tokenPath, TENANT);
    }

    private static Response refresh(String refreshToken, String tokenPath, String resource) {
        RequestSpecification request = given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "refresh_token")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("refresh_token", refreshToken);
        if (resource != null) {
            request.formParam("resource", resource);
        }
        return request.when().post(tokenPath, TENANT);
    }

    private static Map<?, ?> body(Response token) {
        return token.jsonPath().getMap("$");
    }

    private static Map<?, ?> claims(Response token) throws Exception {
        return decodeJwtClaims(token.jsonPath().getString("access_token"));
    }

    private static Map<?, ?> decodeJwtClaims(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        return JacksonConfig.jsonMapper().readValue(Base64.getUrlDecoder().decode(parts[1]), Map.class);
    }
}
