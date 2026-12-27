package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** App roles defined on an API, assigned through Graph, and carried in the {@code roles} claim. */
@QuarkusTest
class AppRoleAssignmentsTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String TOKEN = "/" + TENANT + "/oauth2/v2.0/token";
    private static final String READ_ROLE = "11111111-aaaa-4aaa-8aaa-000000000001";
    private static final String WRITE_ROLE = "11111111-aaaa-4aaa-8aaa-000000000002";

    private final ObjectMapper mapper = CoreJackson.jsonMapper();
    private String graphToken;
    private String apiUri;
    private String apiSpId;

    @BeforeEach
    void registerAnApiWithTwoRoles() {
        given().when().post("/_admin/reset").then().statusCode(204);
        graphToken = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "client_credentials").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", "https://graph.microsoft.com/.default")
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        apiUri = "api://roles-api-" + UUID.randomUUID();
        String apiAppId = createApplication("{\"displayName\": \"roles api\", \"identifierUris\": [\"" + apiUri + "\"],"
                + " \"appRoles\": ["
                + "{\"id\": \"" + READ_ROLE + "\", \"value\": \"Data.Read\", \"isEnabled\": true, \"allowedMemberTypes\": [\"Application\", \"User\"]},"
                + "{\"id\": \"" + WRITE_ROLE + "\", \"value\": \"Data.Write\", \"isEnabled\": true, \"allowedMemberTypes\": [\"Application\"]}]}");
        apiSpId = servicePrincipalId(apiAppId);
    }

    @Test
    void aClientCredentialsTokenCarriesTheRolesAssignedToTheCallingApp() throws Exception {
        String clientAppId = createApplication("{\"displayName\": \"caller\"}");
        assign(servicePrincipalId(clientAppId), READ_ROLE).statusCode(201)
                .body("principalType", is("ServicePrincipal")).body("resourceId", is(apiSpId))
                .body("appRoleId", is(READ_ROLE));

        JsonNode claims = appToken(clientAppId);
        assertEquals(1, claims.path("roles").size());
        assertEquals("Data.Read", claims.path("roles").get(0).asString());
        assertEquals("app", claims.path("idtyp").asString());
    }

    @Test
    void aClientWithoutAnAssignmentGetsNoRolesClaim() throws Exception {
        String clientAppId = createApplication("{\"displayName\": \"unassigned caller\"}");

        assertFalse(appToken(clientAppId).has("roles"), "Entra omits roles when nothing is assigned");
    }

    @Test
    void aUserTokenCarriesTheRolesAssignedToTheUser() throws Exception {
        assign(EntraStore.DEV_USER_OBJECT_ID, READ_ROLE).statusCode(201).body("principalType", is("User"));

        JsonNode claims = userToken("openid profile " + apiUri + "/access_as_user");
        assertEquals("Data.Read", claims.path("roles").get(0).asString());
        assertEquals("access_as_user", claims.path("scp").asString());
        assertFalse(userToken("openid profile").has("roles"), "a Graph token carries no roles of the API");
    }

    @Test
    void aGroupsRolesReachItsMembersThroughEveryUserGrant() throws Exception {
        assign(EntraStore.DEV_GROUP_OBJECT_ID, WRITE_ROLE).statusCode(201).body("principalType", is("Group"));

        String scope = "openid offline_access " + apiUri + "/access_as_user";
        assertEquals("Data.Write", userToken(scope).path("roles").get(0).asString());
        Response password = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "password").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("username", EntraStore.DEV_USER_UPN).formParam("password", "any").formParam("scope", scope)
                .when().post(TOKEN);
        password.then().statusCode(200);
        assertEquals("Data.Write", claims(password.path("access_token")).path("roles").get(0).asString());
        String refreshed = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "refresh_token").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("refresh_token", password.<String>path("refresh_token"))
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        assertEquals("Data.Write", claims(refreshed).path("roles").get(0).asString());
    }

    @Test
    void theSameAssignmentTwiceIsRefused() {
        assign(EntraStore.DEV_USER_OBJECT_ID, READ_ROLE).statusCode(201);
        assign(EntraStore.DEV_USER_OBJECT_ID, READ_ROLE).statusCode(400)
                .body("error.message", containsString("already exists"));
        assign(EntraStore.DEV_USER_OBJECT_ID, WRITE_ROLE).statusCode(201);
    }

    @Test
    void assignmentsAreListedAndRevokedThroughGraph() {
        String clientSp = servicePrincipalId(createApplication("{\"displayName\": \"listed caller\"}"));
        String assignmentId = assign(clientSp, WRITE_ROLE).statusCode(201).extract().path("id");

        given().header("Authorization", "Bearer " + graphToken)
                .when().get("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(200).body("value.id", contains(assignmentId)).body("value[0].principalId", is(clientSp));
        given().header("Authorization", "Bearer " + graphToken)
                .when().delete("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo/" + assignmentId)
                .then().statusCode(204);
        given().header("Authorization", "Bearer " + graphToken)
                .when().get("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(200).body("value", empty());
        given().header("Authorization", "Bearer " + graphToken)
                .when().delete("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo/" + assignmentId)
                .then().statusCode(404);
    }

    @Test
    void anAssignmentNeedsARoleTheApiDefinesAndAMatchingResource() {
        String clientSp = servicePrincipalId(createApplication("{\"displayName\": \"refused caller\"}"));

        assign(clientSp, UUID.randomUUID().toString()).statusCode(400)
                .body("error.message", containsString("Permission being assigned was not found"));
        given().header("Authorization", "Bearer " + graphToken).contentType("application/json")
                .body("{\"principalId\": \"" + clientSp + "\", \"resourceId\": \"" + clientSp + "\", \"appRoleId\": \"" + READ_ROLE + "\"}")
                .when().post("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(400);
        assign(UUID.randomUUID().toString(), READ_ROLE).statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "\"text\"", "{"})
    void anAssignmentBodyThatIsNotAnObjectIsRefused(String body) {
        given().header("Authorization", "Bearer " + graphToken).contentType("application/json").body(body)
                .when().post("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(400).body("error.message", containsString("JSON object"));
    }

    @Test
    void anAssignmentWithoutAResourceIdIsRefused() {
        given().header("Authorization", "Bearer " + graphToken).contentType("application/json")
                .body("{\"principalId\": \"" + EntraStore.DEV_USER_OBJECT_ID + "\", \"appRoleId\": \"" + READ_ROLE + "\"}")
                .when().post("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(400).body("error.message", containsString("resourceId"));
    }

    @Test
    void anAssignmentGoesWithItsDeletedPrincipal() {
        String clientAppId = createApplication("{\"displayName\": \"deleted caller\"}");
        assign(servicePrincipalId(clientAppId), READ_ROLE).statusCode(201);
        String applicationId = given().header("Authorization", "Bearer " + graphToken)
                .when().get("/v1.0/applications(appId='" + clientAppId + "')").then().statusCode(200).extract().path("id");
        given().header("Authorization", "Bearer " + graphToken)
                .when().delete("/v1.0/applications/" + applicationId).then().statusCode(204);

        given().header("Authorization", "Bearer " + graphToken)
                .when().get("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo")
                .then().statusCode(200).body("value", empty());
    }

    private ValidatableResponse assign(String principalId, String appRoleId) {
        return given().header("Authorization", "Bearer " + graphToken).contentType("application/json")
                .body("{\"principalId\": \"" + principalId + "\", \"resourceId\": \"" + apiSpId + "\", \"appRoleId\": \"" + appRoleId + "\"}")
                .when().post("/v1.0/servicePrincipals/" + apiSpId + "/appRoleAssignedTo").then();
    }

    private String createApplication(String body) {
        return given().header("Authorization", "Bearer " + graphToken).contentType("application/json").body(body)
                .when().post("/v1.0/applications").then().statusCode(201).extract().path("appId");
    }

    private String servicePrincipalId(String appId) {
        return given().header("Authorization", "Bearer " + graphToken)
                .queryParam("$filter", "appId eq '" + appId + "'")
                .when().get("/v1.0/servicePrincipals").then().statusCode(200).extract().path("value[0].id");
    }

    private JsonNode appToken(String clientAppId) throws Exception {
        String token = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "client_credentials").formParam("client_id", clientAppId)
                .formParam("client_secret", "any").formParam("scope", apiUri + "/.default")
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        return claims(token);
    }

    private JsonNode userToken(String scope) throws Exception {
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
        assertTrue(code != null, "authorize must redirect with a code");
        String token = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "authorization_code").formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("redirect_uri", "https://app.local/callback").formParam("code", code)
                .when().post(TOKEN).then().statusCode(200).extract().path("access_token");
        return claims(token);
    }

    private JsonNode claims(String jwt) throws Exception {
        return mapper.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }
}
