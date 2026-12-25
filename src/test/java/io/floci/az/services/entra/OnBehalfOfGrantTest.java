package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A middle-tier API exchanges its caller's user token for a token to a downstream API. */
@QuarkusTest
class OnBehalfOfGrantTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String TOKEN = "/" + TENANT + "/oauth2/v2.0/token";
    private static final String DOWNSTREAM_ROLE = "22222222-bbbb-4bbb-8bbb-000000000001";

    @Inject
    TokenIssuer tokens;

    private final ObjectMapper mapper = CoreJackson.jsonMapper();
    private String graphToken;
    private String middleUri;
    private String middleAppId;
    private String downstreamUri;
    private String downstreamAppId;

    @BeforeEach
    void registerAMiddleTierAndADownstreamApi() {
        given().when().post("/_admin/reset").then().statusCode(204);
        graphToken = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "client_credentials").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", "https://graph.microsoft.com/.default")
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        middleUri = "api://middle-" + UUID.randomUUID();
        downstreamUri = "api://downstream-" + UUID.randomUUID();
        middleAppId = createApplication("{\"displayName\": \"middle tier\", \"identifierUris\": [\"" + middleUri + "\"]}");
        downstreamAppId = createApplication("{\"displayName\": \"downstream\", \"identifierUris\": [\"" + downstreamUri + "\"],"
                + " \"appRoles\": [{\"id\": \"" + DOWNSTREAM_ROLE + "\", \"value\": \"Records.Read\", \"isEnabled\": true,"
                + " \"allowedMemberTypes\": [\"User\"]}]}");
    }

    @Test
    void theMiddleTierGetsADownstreamTokenThatKeepsTheUser() throws Exception {
        String userToken = signIn("openid profile " + middleUri + "/access_as_user");
        JsonNode user = claims(userToken);
        assertEquals(middleAppId, user.path("aud").asString(), "the user token is for the middle tier");

        Response exchanged = obo(userToken, downstreamUri + "/access_as_user").post(TOKEN)
                .then().statusCode(200).body("token_type", is("Bearer"))
                .body("scope", is(downstreamUri + "/access_as_user")).extract().response();
        JsonNode downstream = claims(exchanged.path("access_token"));
        assertEquals(downstreamAppId, downstream.path("aud").asString());
        assertEquals(user.path("oid").asString(), downstream.path("oid").asString());
        assertEquals(user.path("sub").asString(), downstream.path("sub").asString());
        assertEquals(user.path("tid").asString(), downstream.path("tid").asString());
        assertEquals(user.path("preferred_username").asString(), downstream.path("preferred_username").asString());
        assertEquals("access_as_user", downstream.path("scp").asString());
        assertEquals(middleAppId, downstream.path("azp").asString(), "the token names the middle tier as its client");
        assertFalse(downstream.has("idtyp"), "it is a user token, not an app-only one");
    }

    @Test
    void theDownstreamTokenCarriesTheUsersRolesOnTheDownstreamApi() throws Exception {
        String downstreamSp = given().header("Authorization", "Bearer " + graphToken)
                .queryParam("$filter", "appId eq '" + downstreamAppId + "'")
                .when().get("/v1.0/servicePrincipals").then().extract().path("value[0].id");
        given().header("Authorization", "Bearer " + graphToken).contentType("application/json")
                .body("{\"principalId\": \"" + EntraStore.DEV_USER_OBJECT_ID + "\", \"resourceId\": \"" + downstreamSp
                        + "\", \"appRoleId\": \"" + DOWNSTREAM_ROLE + "\"}")
                .when().post("/v1.0/servicePrincipals/" + downstreamSp + "/appRoleAssignedTo").then().statusCode(201);

        String exchanged = obo(signIn("openid " + middleUri + "/access_as_user"), downstreamUri + "/access_as_user")
                .post(TOKEN).then().statusCode(200).extract().path("access_token");
        assertEquals("Records.Read", claims(exchanged).path("roles").get(0).asString());
    }

    @Test
    void theScopesMsalAddsGetAnIdTokenClientInfoAndARefreshToken() throws Exception {
        String scope = downstreamUri + "/access_as_user openid profile offline_access";
        Response exchanged = obo(signIn("openid " + middleUri + "/access_as_user"), scope).formParam("client_info", "1")
                .post(TOKEN).then().statusCode(200).body("client_info", notNullValue()).extract().response();
        JsonNode idToken = claims(exchanged.path("id_token"));
        assertEquals(middleAppId, idToken.path("aud").asString());
        assertEquals(EntraStore.DEV_USER_UPN, idToken.path("preferred_username").asString());

        String refreshed = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "refresh_token").formParam("client_id", middleAppId)
                .formParam("client_secret", "any")
                .formParam("refresh_token", exchanged.<String>path("refresh_token"))
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        assertEquals(downstreamAppId, claims(refreshed).path("aud").asString());
        assertEquals("access_as_user", claims(refreshed).path("scp").asString());
    }

    @Test
    void anAppOnlyAssertionIsRefused() {
        String appToken = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "client_credentials").formParam("client_id", middleAppId)
                .formParam("client_secret", "any").formParam("scope", middleUri + "/.default")
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");

        obo(appToken, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error", is("invalid_grant")).body("error_codes", contains(50013));
    }

    @Test
    void anIdTokenIsNotAnAssertion() {
        String idToken = tokens.issueIdToken(new TokenIssuer.TokenSpec(TENANT, "http://localhost/" + TENANT + "/v2.0",
                middleAppId, EntraStore.DEV_USER_OBJECT_ID, EntraStore.DEV_USER_OBJECT_ID, middleAppId, "openid",
                "2.0", null, 3600), null, "user", EntraStore.DEV_USER_UPN, null);

        obo(idToken, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error", is("invalid_grant")).body("error_codes", contains(50013))
                .body("error_description", containsString("not an access token"));
    }

    @Test
    void anAssertionFromAnotherTenantIsRefused() {
        String other = UUID.randomUUID().toString();
        String foreign = tokens.issue(new TokenIssuer.TokenSpec(other, "http://localhost/" + other + "/v2.0",
                middleAppId, EntraStore.DEV_USER_OBJECT_ID, EntraStore.DEV_USER_OBJECT_ID, EntraStore.DEV_CLIENT_ID,
                "access_as_user", "2.0", null, 3600));

        obo(foreign, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error", is("invalid_grant")).body("error_codes", contains(50013))
                .body("error_description", containsString("another tenant"));
    }

    @Test
    void aForgedAssertionIsRefusedWhateverExpiryItClaims() {
        Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
        for (String exp : new String[]{"1", "9223372036854775807", "1e400"}) {
            String forged = url.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                    + url.encodeToString(("{\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8)) + ".c2ln";
            obo(forged, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                    .body("error", is("invalid_grant")).body("error_codes", contains(50013));
        }
    }

    @Test
    void anAssertionForAnotherAppIsRefused() {
        String forDownstream = signIn("openid " + downstreamUri + "/access_as_user");

        obo(forDownstream, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error", is("invalid_grant")).body("error_codes", contains(50013))
                .body("error_description", containsString("audience"));
    }

    @Test
    void anExpiredAssertionIsRefused() {
        String expired = tokens.issue(new TokenIssuer.TokenSpec(TENANT, "http://localhost/" + TENANT + "/v2.0",
                middleAppId, EntraStore.DEV_USER_OBJECT_ID, EntraStore.DEV_USER_OBJECT_ID, EntraStore.DEV_CLIENT_ID,
                "access_as_user", "2.0", null, -3600));

        obo(expired, downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error", is("invalid_grant")).body("error_codes", contains(500133));
    }

    @Test
    void anAssertionThatIsNotAJwtOrIsMissingIsRefused() {
        obo("not-a-jwt", downstreamUri + "/access_as_user").post(TOKEN).then().statusCode(400)
                .body("error_codes", contains(50013));
        given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", OnBehalfOfGrant.GRANT_TYPE).formParam("client_id", middleAppId)
                .formParam("client_secret", "any").formParam("requested_token_use", "on_behalf_of")
                .formParam("scope", downstreamUri + "/access_as_user")
                .when().post(TOKEN).then().statusCode(400).body("error_codes", contains(900144));
        given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", OnBehalfOfGrant.GRANT_TYPE).formParam("client_id", middleAppId)
                .formParam("client_secret", "any").formParam("assertion", "x")
                .formParam("scope", downstreamUri + "/access_as_user")
                .when().post(TOKEN).then().statusCode(400).body("error_codes", contains(900144));
    }

    private RequestSpecification obo(String assertion, String scope) {
        return given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", OnBehalfOfGrant.GRANT_TYPE)
                .formParam("client_id", middleAppId).formParam("client_secret", "any")
                .formParam("assertion", assertion).formParam("scope", scope)
                .formParam("requested_token_use", "on_behalf_of");
    }

    private String createApplication(String body) {
        return given().header("Authorization", "Bearer " + graphToken).contentType("application/json").body(body)
                .when().post("/v1.0/applications").then().statusCode(201).extract().path("appId");
    }

    private String signIn(String scope) {
        Response authorize = given().redirects().follow(false)
                .queryParam("client_id", EntraStore.DEV_CLIENT_ID).queryParam("redirect_uri", "https://app.local/callback")
                .queryParam("response_type", "code").queryParam("scope", scope)
                .when().get("/" + TENANT + "/oauth2/v2.0/authorize");
        String code = null;
        for (String pair : URI.create(authorize.header("Location")).getRawQuery().split("&")) {
            if (pair.startsWith("code=")) {
                code = URLDecoder.decode(pair.substring(5), StandardCharsets.UTF_8);
            }
        }
        return given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "authorization_code").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("redirect_uri", "https://app.local/callback").formParam("code", code)
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
    }

    private JsonNode claims(String jwt) throws Exception {
        return mapper.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }
}
