package io.floci.az.services.entra;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code aud} and {@code scp} of access tokens, by the resource the request's scopes name. */
@QuarkusTest
class DelegatedAccessTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000000";
    private static final String TOKEN = "/" + TENANT + "/oauth2/v2.0/token";
    private static final String REDIRECT = "https://app.local/callback";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String apiUri;
    private String apiAppId;

    @BeforeEach
    void registerApi() {
        apiUri = "api://delegated-access-" + UUID.randomUUID();
        apiAppId = given().contentType("application/json").body("""
                {"displayName": "delegated access api", "identifierUris": ["%s"],
                 "api": {"oauth2PermissionScopes": [
                   {"id": "%s", "value": "access_as_user", "type": "User", "isEnabled": true},
                   {"id": "%s", "value": "retired", "type": "User", "isEnabled": false}]}}
                """.formatted(apiUri, UUID.randomUUID(), UUID.randomUUID()))
                .post("/v1.0/applications").then().statusCode(201).extract().path("appId");
    }

    @Test
    void anApiScopeIssuesItsTokenForTheApiWithShortScopeNames() throws Exception {
        String scope = "openid profile " + apiUri + "/access_as_user";
        for (Response response : new Response[]{password(scope), code(scope)}) {
            JsonNode access = claims(response, "access_token");
            assertEquals(apiAppId, access.path("aud").asString());
            assertEquals("access_as_user", access.path("scp").asString());
            assertEquals(EntraStore.DEV_CLIENT_ID, claims(response, "id_token").path("aud").asString());
            assertEquals(apiUri + "/access_as_user", response.path("scope"));
        }
    }

    @Test
    void anApiNamedByItsApplicationIdOrAskedForDefaultResolvesToo() throws Exception {
        for (String scope : new String[]{apiAppId + "/access_as_user", apiUri + "/.default",
                apiUri + "/access_as_user https://graph.microsoft.com/User.Read"}) {
            JsonNode access = claims(password(scope), "access_token");
            assertEquals(apiAppId, access.path("aud").asString(), scope);
            assertEquals("access_as_user", access.path("scp").asString(), scope);
        }
    }

    @Test
    void oneApiNamedInSeveralWaysKeepsEveryScope() throws Exception {
        String scope = apiUri + "/access_as_user " + apiAppId + "/read " + apiUri.toUpperCase(Locale.ROOT) + "/write";
        Response response = password(scope);
        JsonNode access = claims(response, "access_token");
        assertEquals(apiAppId, access.path("aud").asString());
        assertEquals("access_as_user read write", access.path("scp").asString());
        assertEquals(scope, response.path("scope"));
    }

    @Test
    void clientCredentialsNameTheApiByItsStoredApplicationId() throws Exception {
        for (String resource : new String[]{apiAppId.toUpperCase(Locale.ROOT), apiUri.toUpperCase(Locale.ROOT)}) {
            Response response = given().formParam("grant_type", "client_credentials")
                    .formParam("client_id", EntraStore.DEV_CLIENT_ID).formParam("client_secret", "any")
                    .formParam("scope", resource + "/.default").post(TOKEN).then().statusCode(200).extract().response();
            assertEquals(apiAppId, claims(response, "access_token").path("aud").asString(), resource);
        }
    }

    @Test
    void aPermissionScopeWithoutATextValueIsSkipped() throws Exception {
        String uri = "api://odd-scope-" + UUID.randomUUID();
        given().contentType("application/json").body("""
                {"displayName": "odd scope", "identifierUris": ["%s"],
                 "api": {"oauth2PermissionScopes": [{"value": {}}, {"value": "read"}]}}
                """.formatted(uri)).post("/v1.0/applications").then().statusCode(201);
        assertEquals("read", claims(password(uri + "/.default"), "access_token").path("scp").asString());
    }

    @Test
    void theResponseReportsOnlyTheScopesTheTokenCovers() {
        String scope = "openid offline_access " + apiUri + "/access_as_user https://graph.microsoft.com/User.Read";
        Response code = code(scope);
        Response refreshed = client().formParam("grant_type", "refresh_token")
                .formParam("refresh_token", code.<String>path("refresh_token")).formParam("scope", scope)
                .post(TOKEN).then().statusCode(200).extract().response();
        for (Response response : new Response[]{password(scope), code, refreshed}) {
            assertEquals(apiUri + "/access_as_user", response.path("scope"));
        }
    }

    @Test
    void anApplicationIdAloneNamesThatApplication() throws Exception {
        JsonNode own = claims(password("openid " + EntraStore.DEV_CLIENT_ID), "access_token");
        assertEquals(EntraStore.DEV_CLIENT_ID, own.path("aud").asString());
        JsonNode api = claims(password("openid " + apiAppId), "access_token");
        assertEquals(apiAppId, api.path("aud").asString());
        assertEquals("access_as_user", api.path("scp").asString());
    }

    @Test
    void oidcAndGraphScopesIssueAGraphToken() throws Exception {
        JsonNode oidc = claims(code("openid profile offline_access"), "access_token");
        assertEquals(Scopes.GRAPH_APP_ID, oidc.path("aud").asString());
        assertEquals("openid profile", oidc.path("scp").asString());

        for (String graph : new String[]{"User.Read", "https://graph.microsoft.com/User.Read"}) {
            JsonNode access = claims(password("openid " + graph), "access_token");
            assertEquals(Scopes.GRAPH_APP_ID, access.path("aud").asString(), graph);
            assertEquals("openid User.Read", access.path("scp").asString(), graph);
        }
    }

    @Test
    void anUnregisteredResourceKeepsTheClientAudienceAndRequestedScopes() throws Exception {
        String scope = "openid api://nobody-registers-this/read";
        JsonNode access = claims(password(scope), "access_token");
        assertEquals(EntraStore.DEV_CLIENT_ID, access.path("aud").asString());
        assertEquals(scope, access.path("scp").asString());
    }

    @Test
    void aSignInRefreshTokenCanBeRedeemedForTheApi() throws Exception {
        String refresh = code("openid offline_access").path("refresh_token");
        Response renewed = client().formParam("grant_type", "refresh_token").formParam("refresh_token", refresh)
                .formParam("scope", "openid offline_access " + apiUri + "/access_as_user")
                .post(TOKEN).then().statusCode(200).extract().response();
        JsonNode access = claims(renewed, "access_token");
        assertEquals(apiAppId, access.path("aud").asString());
        assertEquals("access_as_user", access.path("scp").asString());
    }

    @Test
    void userInfoAndMeTakeAGraphTokenAndRefuseAnApiToken() {
        String graph = code("openid profile").path("access_token");
        String api = code("openid " + apiUri + "/access_as_user").path("access_token");
        for (String path : new String[]{"/oidc/userinfo", "/v1.0/me"}) {
            given().auth().oauth2(graph).get(path).then().statusCode(200);
            given().auth().oauth2(api).get(path).then().statusCode(401);
        }
    }

    @Test
    void clientCredentialsNameARegisteredApiByItsApplicationId() throws Exception {
        assertEquals(apiAppId, appAudience(apiUri + "/.default"));
        assertEquals("api://nobody-registers-this", appAudience("api://nobody-registers-this/.default"));
    }

    @Test
    void theV1EndpointKeepsTheRequestedResourceAsAudience() throws Exception {
        Response response = client().formParam("grant_type", "client_credentials").formParam("resource", apiUri)
                .post("/" + TENANT + "/oauth2/token").then().statusCode(200).extract().response();
        assertEquals(apiUri, claims(response, "access_token").path("aud").asString());
    }

    private static String appAudience(String scope) throws Exception {
        Response response = client().formParam("grant_type", "client_credentials").formParam("scope", scope)
                .post(TOKEN).then().statusCode(200).extract().response();
        return claims(response, "access_token").path("aud").asString();
    }

    private static RequestSpecification client() {
        return given().contentType("application/x-www-form-urlencoded")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET);
    }

    private static Response password(String scope) {
        return client().formParam("grant_type", "password").formParam("username", EntraStore.DEV_USER_UPN)
                .formParam("password", "unused").formParam("scope", scope)
                .post(TOKEN).then().statusCode(200).extract().response();
    }

    private static Response code(String scope) {
        String location = given().redirects().follow(false)
                .queryParam("client_id", EntraStore.DEV_CLIENT_ID).queryParam("redirect_uri", REDIRECT)
                .queryParam("response_type", "code").queryParam("scope", scope)
                .get("/" + TENANT + "/oauth2/v2.0/authorize")
                .then().statusCode(302).extract().header("Location");
        String code = URI.create(location).getQuery().split("code=")[1].split("&")[0];
        return client().formParam("grant_type", "authorization_code").formParam("code", code)
                .formParam("redirect_uri", REDIRECT)
                .post(TOKEN).then().statusCode(200).extract().response();
    }

    private static JsonNode claims(Response response, String token) throws Exception {
        String jwt = response.path(token);
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }
}
