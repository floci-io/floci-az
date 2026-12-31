package io.floci.az.services.graph;

import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.EntraStore;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.az.services.entra.TokenIssuer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class GraphMeTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String GRAPH = "https://graph.microsoft.com";

    @Inject
    TokenIssuer tokens;

    @Inject
    GraphDirectoryStore store;

    @ParameterizedTest
    @ValueSource(strings = {GRAPH, GRAPH + "/", "00000003-0000-0000-c000-000000000000", EntraStore.DEV_CLIENT_ID})
    void meAnswersTheSignedInUserForEveryGraphAudience(String audience) {
        given().auth().oauth2(userToken(audience)).get("/v1.0/me").then().statusCode(200)
                .body("'@odata.context'", is(GRAPH + "/v1.0/$metadata#users/$entity"))
                .body("id", is(EntraStore.DEV_USER_OBJECT_ID))
                .body("userPrincipalName", is(EntraStore.DEV_USER_UPN))
                .body("displayName", is("floci-az dev user"))
                .body("businessPhones", empty())
                .body("$", hasKey("officeLocation"))
                .body("$", not(hasKey("passwordProfile")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://graph.microsoft.us", "https://microsoftgraph.chinacloudapi.cn"})
    void aTokenForAnotherCloudsGraphIsAnsweredInThatCloud(String graph) {
        String token = userToken(graph);
        given().auth().oauth2(token).get("/v1.0/me").then().statusCode(200)
                .body("'@odata.context'", is(graph + "/v1.0/$metadata#users/$entity"));
        given().auth().oauth2(token).get("/v1.0/me/memberOf").then().statusCode(200)
                .body("'@odata.context'", is(graph + "/v1.0/$metadata#directoryObjects"));
    }

    @Test
    void selectAnswersOnlyTheNamedProperties() {
        given().auth().oauth2(userToken(GRAPH)).queryParam("$select", "displayName,officeLocation").get("/v1.0/me")
                .then().statusCode(200)
                .body("'@odata.context'", is(GRAPH + "/v1.0/$metadata#users(displayName,officeLocation)/$entity"))
                .body("displayName", is("floci-az dev user"))
                .body("$", hasKey("officeLocation"))
                .body("size()", is(3));
    }

    @Test
    void selectAnswersTheUserTypeToo() {
        given().auth().oauth2(userToken(GRAPH)).queryParam("$select", "id,userType").get("/v1.0/me")
                .then().statusCode(200).body("userType", is("Member"));
    }

    @Test
    void selectOfAnUnsupportedPropertyIsRejected() {
        given().auth().oauth2(userToken(GRAPH)).queryParam("$select", "passwordProfile").get("/v1.0/me")
                .then().statusCode(400).body("error.code", is("Request_BadRequest"));
    }

    @Test
    void memberOfAnswersTheUsersGroupsAsDirectoryObjects() {
        given().auth().oauth2(userToken(GRAPH)).get("/v1.0/me/memberOf").then().statusCode(200)
                .body("'@odata.context'", is(GRAPH + "/v1.0/$metadata#directoryObjects"))
                .body("value.id", hasItem(EntraStore.DEV_GROUP_OBJECT_ID))
                .body("value.'@odata.type'", everyItem(is("#microsoft.graph.group")))
                .body("value.find { it.id == '" + EntraStore.DEV_GROUP_OBJECT_ID + "' }.displayName",
                        is("floci-az dev group"));
    }

    @Test
    void memberOfFollowsMembershipChanges() {
        String group = given().contentType("application/json").body(Map.of("displayName", "GraphMe group",
                        "mailEnabled", false, "mailNickname", "graph-me", "securityEnabled", true))
                .post("/v1.0/groups").then().statusCode(201).extract().path("id");
        try {
            String token = userToken(GRAPH);
            given().auth().oauth2(token).get("/v1.0/me/memberOf").then().body("value.id", not(hasItem(group)));
            given().contentType("application/json")
                    .body(Map.of("@odata.id", GRAPH + "/v1.0/directoryObjects/" + EntraStore.DEV_USER_OBJECT_ID))
                    .post("/v1.0/groups/{id}/members/$ref", group).then().statusCode(204);
            given().auth().oauth2(token).get("/v1.0/me/memberOf").then().body("value.id", hasItem(group));
        } finally {
            given().delete("/v1.0/groups/{id}", group).then().statusCode(204);
        }
    }

    @Test
    void memberOfAnswersASeededGroupWhoseIdIsNotAGuid() {
        String group = "graph-me-team";
        store.put(GraphDirectoryStore.group(TENANT, group, "GraphMe team", true));
        try {
            store.addLink(TENANT, group, GraphDirectoryStore.MEMBERS, EntraStore.DEV_USER_OBJECT_ID);
            given().auth().oauth2(userToken(GRAPH)).get("/v1.0/me/memberOf").then().statusCode(200)
                    .body("value.find { it.id == '" + group + "' }.displayName", is("GraphMe team"))
                    .body("value.find { it.id == '" + group + "' }.securityIdentifier", nullValue());
        } finally {
            store.delete(TENANT, DirectoryEntitySet.GROUPS, group);
        }
    }

    @Test
    void memberOfRejectsUnsupportedQueryOptions() {
        given().auth().oauth2(userToken(GRAPH)).queryParam("$filter", "displayName eq 'x'").get("/v1.0/me/memberOf")
                .then().statusCode(400).body("error.code", is("Request_BadRequest"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1.0/me", "/v1.0/me/memberOf"})
    void missingInvalidExpiredAndForeignTokensAreUnauthorized(String path) {
        given().get(path).then().statusCode(401)
                .header("WWW-Authenticate", containsString("Bearer"))
                .body("error.code", is("InvalidAuthenticationToken"))
                .body("error.message", is("Access token is empty."));
        for (String token : new String[]{"not-a-token", token(GRAPH, EntraStore.DEV_USER_OBJECT_ID, null, -3600),
                userToken("https://management.azure.com")}) {
            given().auth().oauth2(token).get(path).then().statusCode(401)
                    .body("error.code", is("InvalidAuthenticationToken"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1.0/me", "/v1.0/me/memberOf"})
    void applicationTokensAreRejected(String path) {
        given().auth().oauth2(token(GRAPH, EntraStore.DEV_USER_OBJECT_ID, "app", 300)).get(path).then().statusCode(400)
                .body("error.message", is("/me request is only valid with delegated authentication flow."));
    }

    @Test
    void aUserMissingFromTheDirectoryIsNotFound() {
        given().auth().oauth2(token(GRAPH, "dddddddd-0000-0000-0000-000000000009", null, 300)).get("/v1.0/me")
                .then().statusCode(404).body("error.code", is("Request_ResourceNotFound"));
    }

    @Test
    void otherMethodsAndPathsAreNotServed() {
        given().auth().oauth2(userToken(GRAPH)).delete("/v1.0/me").then().statusCode(405);
        given().auth().oauth2(userToken(GRAPH)).get("/v1.0/me/messages").then().statusCode(404);
    }

    private String userToken(String audience) {
        return token(audience, EntraStore.DEV_USER_OBJECT_ID, null, 300);
    }

    private String token(String audience, String oid, String idtyp, long lifetime) {
        return tokens.issue(new TokenIssuer.TokenSpec(TENANT, "http://localhost/" + TENANT + "/v2.0", audience, oid, oid,
                EntraStore.DEV_CLIENT_ID, idtyp == null ? "User.Read" : null, "2.0", idtyp, lifetime));
    }
}
