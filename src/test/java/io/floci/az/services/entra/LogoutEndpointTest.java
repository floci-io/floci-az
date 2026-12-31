package io.floci.az.services.entra;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class LogoutEndpointTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String V2 = "/" + TENANT + "/oauth2/v2.0/logout";
    private static final String V1 = "/" + TENANT + "/oauth2/logout";
    private static final String APP_URL = "https://app.local/signed-out";

    @ParameterizedTest
    @ValueSource(strings = {V2, V1, "/common/oauth2/v2.0/logout", "/common/oauth2/logout"})
    void redirectsToThePostLogoutUriWithState(String path) {
        // What MSAL.js sends from logoutRedirect(): no client_id, and an id_token_hint only when the app passes one.
        given()
          .redirects().follow(false)
          .queryParam("post_logout_redirect_uri", APP_URL)
          .queryParam("client-request-id", "3f0c1a52-7c5b-4a7e-9f0e-0a4b1b6d2c11")
          .queryParam("state", "a b&c")
          .when().get(path)
          .then()
            .statusCode(302)
            .header("Location", APP_URL + "?state=a+b%26c");
    }

    @Test
    void acceptsAFormPost() {
        given()
          .redirects().follow(false)
          .contentType("application/x-www-form-urlencoded")
          .formParam("post_logout_redirect_uri", APP_URL)
          .formParam("state", "xyz")
          .when().post(V2)
          .then()
            .statusCode(302)
            .header("Location", APP_URL + "?state=xyz");
    }

    @Test
    void anotherMethodIsNotAllowed() {
        given().when().put(V2).then().statusCode(405).header("Allow", "GET, POST");
    }

    @ParameterizedTest
    @CsvSource({
            "https://app.local/, , https://app.local/",
            "https://app.local/?tab=1, xyz, https://app.local/?tab=1&state=xyz",
            "https://app.local/#/signed-out, xyz, https://app.local/?state=xyz#/signed-out",
            "msauth.com.example.app://auth, xyz, msauth.com.example.app://auth?state=xyz"})
    void stateJoinsTheQueryOfThePostLogoutUri(String uri, String state, String location) {
        logout(uri, state, null).statusCode(302).header("Location", location);
    }

    @Test
    void withoutAPostLogoutUriTheUserSeesTheSignedOutPage() {
        assertSignedOutPage(given().redirects().follow(false).when().get(V2).then());
        assertSignedOutPage(given().redirects().follow(false).when().get(V1).then());
        assertSignedOutPage(logout("", "xyz", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/relative", "not a uri", "https://app.local/\r\nX-Injected: 1", "https:"})
    void aPostLogoutUriThatIsNotAnAbsoluteUriShowsTheSignedOutPage(String uri) {
        assertSignedOutPage(logout(uri, null, null));
    }

    @Test
    void anAppWithRedirectUrisIsSentBackOnlyToOneOfThem() {
        String appId = registerApp(Map.of(
                "web", Map.of("redirectUris", List.of("https://web.local/callback")),
                "spa", Map.of("redirectUris", List.of("https://spa.local", "http://localhost:5173/app")),
                "publicClient", Map.of("redirectUris", List.of("msauth.com.example.app://auth"))));
        String idToken = idTokenFor(appId);

        for (String registered : List.of("https://web.local/callback", "https://spa.local", "https://spa.local/",
                "msauth.com.example.app://auth", "http://localhost:4200/app")) {
            logout(registered, null, idToken).statusCode(302).header("Location", registered);
        }
        for (String unregistered : List.of("https://elsewhere.local/", "https://web.local/callback/more",
                "https://web.local/CALLBACK", "https://web.local:8443/callback", "https://localhost:5173/app",
                "http://localhost@elsewhere.local/app", "https://web.local/callback?null",
                "https://web.local/callback#null", "http://localhost:5173/other")) {
            assertSignedOutPage(logout(unregistered, "xyz", idToken));
        }
    }

    @Test
    void anUnregisteredAppAndOneWithoutRedirectUrisAreSentWhereTheyAsk() {
        logout(APP_URL, null, idTokenFor("99999999-9999-9999-9999-999999999999"))
                .statusCode(302).header("Location", APP_URL);
        logout(APP_URL, null, idTokenFor(EntraStore.DEV_CLIENT_ID))
                .statusCode(302).header("Location", APP_URL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "a.b.c", "a.bm90IGpzb24.c", "a.W10.c"})
    void anUnreadableIdTokenHintNamesNoApp(String hint) {
        logout(APP_URL, null, hint).statusCode(302).header("Location", APP_URL);
    }

    @Test
    void refreshTokensOutliveTheSignOut() {
        Response session = signIn(EntraStore.DEV_CLIENT_ID);

        logout(APP_URL, null, session.path("id_token")).statusCode(302);

        given()
          .contentType("application/x-www-form-urlencoded")
          .formParam("grant_type", "refresh_token")
          .formParam("client_id", EntraStore.DEV_CLIENT_ID)
          .formParam("refresh_token", session.<String>path("refresh_token"))
          .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
          .then()
            .statusCode(200)
            .body("access_token", not(emptyOrNullString()));
    }

    private static ValidatableResponse logout(String uri, String state, String idTokenHint) {
        Map<String, String> params = new HashMap<>();
        params.put("post_logout_redirect_uri", uri);
        if (state != null) {
            params.put("state", state);
        }
        if (idTokenHint != null) {
            params.put("id_token_hint", idTokenHint);
        }
        return given().redirects().follow(false).queryParams(params).when().get(V2).then();
    }

    private static void assertSignedOutPage(ValidatableResponse response) {
        response.statusCode(200)
                .contentType(startsWith("text/html"))
                .header("Location", nullValue())
                .body(containsString("You signed out of your account"));
    }

    private static String registerApp(Map<String, Object> platforms) {
        Map<String, Object> body = new HashMap<>(platforms);
        body.put("displayName", "logout test app");
        return given().contentType("application/json").body(body)
                .when().post("/v1.0/applications")
                .then().statusCode(201)
                .extract().path("appId");
    }

    private static String idTokenFor(String clientId) {
        return signIn(clientId).path("id_token");
    }

    private static Response signIn(String clientId) {
        String location = given()
                .redirects().follow(false)
                .queryParam("client_id", clientId)
                .queryParam("redirect_uri", "https://signin.local/callback")
                .queryParam("response_type", "code")
                .queryParam("scope", "openid offline_access")
                .when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
                .header("Location");
        String code = URI.create(location).getQuery().replaceAll("(?:.*&)?code=([^&]+).*", "$1");
        return given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "authorization_code")
                .formParam("client_id", clientId)
                .formParam("redirect_uri", "https://signin.local/callback")
                .formParam("code", code)
                .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
                .then().statusCode(200)
                .extract().response();
    }
}
