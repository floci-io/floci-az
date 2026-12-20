package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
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
    private static final String GRAPH = "00000003-0000-0000-c000-000000000000";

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
            .body("scope", is("user_impersonation"))
            .body("token_type", is("Bearer"));
        Map<?, ?> body = body(token);
        assertTimesMatchTheAccessToken(body);
        assertEquals(VAULT, claims(token).get("aud"));
        assertEquals("user_impersonation", claims(token).get("scp"));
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
    void aRefreshNamingNoResourceKeepsTheLastRefreshsResource() throws Exception {
        // Live Entra: after a refresh for Key Vault, a refresh naming no resource was for Key Vault again.
        String first = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");
        String second = refresh(first, V1_TOKEN, VAULT).jsonPath().getString("refresh_token");

        Response token = refresh(second, V1_TOKEN, null);

        token.then().statusCode(200).body("resource", is(VAULT));
        assertEquals(VAULT, claims(token).get("aud"));
    }

    @Test
    void aRefreshForAnotherResourceCarriesUserImpersonation() throws Exception {
        // Live Entra refreshed a Graph grant with nine permissions for Key Vault and ARM as user_impersonation, and
        // back for Graph with all nine.
        String code = codeOf(v2Authorize("openid offline_access api://res/read api://res/write"));
        String first = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response vault = refresh(first, V1_TOKEN, VAULT);
        vault.then().statusCode(200).body("resource", is(VAULT)).body("scope", is("user_impersonation"));
        assertEquals("user_impersonation", claims(vault).get("scp"));

        Response back = refresh(vault.jsonPath().getString("refresh_token"), V1_TOKEN, "api://res");
        back.then().statusCode(200).body("resource", is("api://res")).body("scope", is("read write"));
        assertEquals("read write", claims(back).get("scp"));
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
    void aV2CodeForABarePermissionIsAGraphTokenAtV1() throws Exception {
        // Live Entra: a v2 code for openid User.Read offline_access, redeemed at v1, was for Graph's app id with
        // scope and scp User.Read openid offline_access, and its refresh at v1 stayed on Graph with User.Read.
        String code = codeOf(v2Authorize("openid User.Read offline_access"));
        Response token = redeem(code, V1_TOKEN);

        token.then().statusCode(200)
            .body("resource", is(GRAPH))
            .body("scope", is("User.Read openid offline_access"));
        assertEquals(GRAPH, claims(token).get("aud"));
        assertEquals("User.Read openid offline_access", claims(token).get("scp"));

        Response v1 = refresh(token.jsonPath().getString("refresh_token"), V1_TOKEN, null);
        v1.then().statusCode(200).body("resource", is(GRAPH)).body("scope", is("User.Read"));
        assertEquals(GRAPH, claims(v1).get("aud"));

        Response v2 = refresh(v1.jsonPath().getString("refresh_token"), V2_TOKEN, null);
        v2.then().statusCode(200).body("scope", is("https://graph.microsoft.com/User.Read"));
        assertEquals(GRAPH, claims(v2).get("aud"));
    }

    @Test
    void aV2CodeForAnAppIdScopeIsATokenForThatApp() throws Exception {
        // Learn's scopes page allows an app id in place of a resource URI; not probed live.
        String code = codeOf(v2Authorize("openid " + GRAPH + "/User.Read offline_access"));

        Response token = redeem(code, V1_TOKEN);

        token.then().statusCode(200).body("resource", is(GRAPH));
        assertEquals(GRAPH, claims(token).get("aud"));
        assertEquals("User.Read openid offline_access", claims(token).get("scp"));
    }

    @Test
    void aV2CodeMixingGraphSpellingsKeepsEveryGraphPermission() throws Exception {
        // Not probed live: bare and URL-qualified Graph permissions both name Graph.
        String code = codeOf(v2Authorize("User.Read https://graph.microsoft.com/Mail.Read offline_access"));

        Response token = redeem(code, V1_TOKEN);

        token.then().statusCode(200).body("resource", is("https://graph.microsoft.com"))
            .body("scope", is("User.Read Mail.Read"));
        assertEquals("User.Read Mail.Read", claims(token).get("scp"));
    }

    @Test
    void aV1AuthorizeCodeMixingGraphSpellingsLeavesTheBarePermissionOut() throws Exception {
        // A v1 authorize code's bare scopes are a sign-in's, so only the qualified permission is Graph's.
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", REDIRECT)
          .queryParam("response_type", "code")
          .queryParam("scope", "https://graph.microsoft.com/Mail.Read User.Read")
          .when().get("/{tenant}/oauth2/authorize", TENANT);

        Response token = redeem(codeOf(authorize), V1_TOKEN);

        token.then().statusCode(200).body("resource", is("https://graph.microsoft.com")).body("scope", is("Mail.Read"));
    }

    @Test
    void aV2RefreshEchoingTheResourceScopeKeepsTheResource() throws Exception {
        // MSAL sends back the scope the last response reported; not probed live.
        String refresh = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, STORAGE + "/user_impersonation");

        token.then().statusCode(200).body("scope", is(STORAGE + "/user_impersonation"));
        assertEquals(STORAGE, claims(token).get("aud"));
    }

    @Test
    void aV2RefreshForOtherScopesStillMintsAClientToken() throws Exception {
        String refresh = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "api://res/read");

        token.then().statusCode(200);
        assertEquals(EntraStore.DEV_CLIENT_ID, claims(token).get("aud"));
    }

    @Test
    void aScopedV2RefreshInBetweenKeepsTheResourceAV1RefreshSwitchedTo() throws Exception {
        // Not probed live: storage, switch to Key Vault at v1, renew for other scopes at v2, renew at v1 with no
        // resource.
        String first = redeem(codeOf(v1Authorize(STORAGE)), V1_TOKEN).jsonPath().getString("refresh_token");
        String second = refresh(first, V1_TOKEN, VAULT).jsonPath().getString("refresh_token");
        String third = scopedRefresh(second, "api://res/read").jsonPath().getString("refresh_token");

        Response token = refresh(third, V1_TOKEN, null);

        token.then().statusCode(200).body("resource", is(VAULT));
        assertEquals(VAULT, claims(token).get("aud"));
    }

    @Test
    void aV1SignInRefreshesAsASignIn() throws Exception {
        // Live Entra refreshed a v1 sign-in code (openid User.Read, no resource) with the same shape: no resource,
        // scope or not_before.
        Response authorize = given()
          .redirects().follow(false)
          .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
          .queryParam("redirect_uri", REDIRECT)
          .queryParam("response_type", "code")
          .queryParam("scope", "openid User.Read")
          .when().get("/{tenant}/oauth2/authorize", TENANT);
        String refresh = redeem(codeOf(authorize), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = refresh(refresh, V1_TOKEN, null);

        token.then().statusCode(200).body("refresh_token", not(emptyOrNullString()));
        assertEquals(Set.of("access_token", "expires_in", "ext_expires_in", "expires_on", "refresh_token",
                "token_type"), body(token).keySet());
        assertEquals(EntraStore.DEV_CLIENT_ID, claims(token).get("aud"));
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
    void aV2RefreshNamingOneHeldPermissionGetsEveryHeldPermission() throws Exception {
        // Live Entra answered a session holding User.Read Mail.Read with both, and an id_token, for a refresh asking
        // User.Read alone and no openid.
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "api://res/read");

        token.then().statusCode(200).body("scope", is("api://res/read api://res/write"))
            .body("id_token", not(emptyOrNullString()));
        Map<?, ?> claims = claims(token);
        assertEquals("api://res", claims.get("aud"));
        assertEquals("read write", claims.get("scp"));
    }

    @Test
    void aV2RefreshCannotAddAPermissionTheSessionNeverHeld() throws Exception {
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        // Live Entra refused a never-consented permission, alone or next to consented ones, this way, and the refresh
        // token stayed usable.
        scopedRefresh(refresh, "api://res/admin").then().statusCode(400)
            .body("error", is("invalid_grant")).body("error_codes", is(List.of(65001)))
            .body("suberror", is("consent_required"))
            .body("error_description", startsWith("AADSTS65001: The user or administrator has not consented to use "
                    + "the application with ID '" + EntraStore.DEV_CLIENT_ID + "'"));
        scopedRefresh(refresh, "api://res/read api://res/admin").then().statusCode(400)
            .body("error", is("invalid_grant")).body("error_codes", is(List.of(65001)))
            .body("suberror", is("consent_required"));

        Response token = scopedRefresh(refresh, "api://res/read");
        token.then().statusCode(200).body("scope", is("api://res/read api://res/write"));
        assertEquals("read write", claims(token).get("scp"));
    }

    @Test
    void aV2RefreshOfAV1ResourceSessionIsNotRefusedForANamedPermission() throws Exception {
        String refresh = redeem(codeOf(v1Authorize("api://res")), V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "api://res/read");

        token.then().statusCode(200).body("scope", is("api://res/user_impersonation"));
        Map<?, ?> claims = claims(token);
        assertEquals("api://res", claims.get("aud"));
        assertEquals("user_impersonation", claims.get("scp"));
    }

    @Test
    void aV2RefreshMatchesHeldPermissionsWithoutCase() throws Exception {
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "api://res/READ");

        token.then().statusCode(200);
        assertEquals("read write", claims(token).get("scp"));
    }

    @Test
    void aV2RefreshOfAGraphSessionIsRefusedOnlyForAnUnheldPermission() {
        // The live probe was a Graph session: user.read in any case refreshed, Calendars.Read was refused.
        String code = codeOf(v2Authorize("openid User.Read Mail.Read"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        scopedRefresh(refresh, "https://graph.microsoft.com/user.read").then().statusCode(200);
        scopedRefresh(refresh, "https://graph.microsoft.com/Calendars.Read").then().statusCode(400)
            .body("error", is("invalid_grant")).body("error_codes", is(List.of(65001)))
            .body("suberror", is("consent_required"))
            .body("error_description", containsString("named 'floci-az dev app'"));
    }

    @Test
    void theOidcScopesAV2RefreshSendsAlongsideAreNotUnheldPermissions() throws Exception {
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "openid profile offline_access api://res/read");

        token.then().statusCode(200).body("scope", is("api://res/read api://res/write"));
        assertEquals("read write", claims(token).get("scp"));
    }

    @Test
    void aDefaultScopeV2RefreshForTheGrantsResourceKeepsEveryPermission() throws Exception {
        String code = codeOf(v2Authorize("openid api://res/read api://res/write"));
        String refresh = redeem(code, V1_TOKEN).jsonPath().getString("refresh_token");

        Response token = scopedRefresh(refresh, "api://res/.default");

        token.then().statusCode(200).body("scope", is("api://res/read api://res/write"));
        assertEquals("read write", claims(token).get("scp"));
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

    private static Response scopedRefresh(String refreshToken, String scope) {
        return given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "refresh_token")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("refresh_token", refreshToken)
          .formParam("scope", scope)
          .when().post(V2_TOKEN, TENANT);
    }

    private static Map<?, ?> body(Response token) {
        return token.jsonPath().getMap("$");
    }

    private static Map<?, ?> claims(Response token) throws Exception {
        return decodeJwtClaims(token.jsonPath().getString("access_token"));
    }

    private static Map<?, ?> decodeJwtClaims(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        return CoreJackson.jsonMapper().readValue(Base64.getUrlDecoder().decode(parts[1]), Map.class);
    }
}
