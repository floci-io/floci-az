package io.floci.az.services.graph;

import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GraphGroupWritesTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String GRAPH = "https://graph.microsoft.com/v1.0/";

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String user = UUID.randomUUID().toString();
    private final String servicePrincipal = UUID.randomUUID().toString();
    private final String parent = UUID.randomUUID().toString();
    private final List<String> created = new ArrayList<>();

    @Inject
    GraphDirectoryStore store;

    @BeforeEach
    void seed() {
        store.put(GraphDirectoryStore.user(TENANT, user, run + "@example.test", "Member " + run, run + "@example.test"));
        store.put(GraphDirectoryStore.servicePrincipal(TENANT, servicePrincipal, UUID.randomUUID().toString(), "sp " + run));
        store.put(GraphDirectoryStore.group(TENANT, parent, "Parent " + run, true));
    }

    @AfterEach
    void cleanUp() {
        created.forEach(id -> store.delete(TENANT, DirectoryEntitySet.GROUPS, id));
        store.delete(TENANT, DirectoryEntitySet.GROUPS, parent);
        store.delete(TENANT, DirectoryEntitySet.USERS, user);
        store.delete(TENANT, DirectoryEntitySet.SERVICE_PRINCIPALS, servicePrincipal);
    }

    private Map<String, Object> securityGroup() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("displayName", "Operations " + run);
        body.put("mailEnabled", false);
        body.put("mailNickname", "ops-" + run);
        body.put("securityEnabled", true);
        return body;
    }

    private String create(Map<String, Object> body) {
        String id = given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(201)
                .extract().path("id");
        created.add(id);
        return id;
    }

    private void assertNoGroupNamed(String displayName) {
        given().queryParam("$filter", "displayName eq '" + displayName + "'")
                .when().get("/v1.0/groups").then().statusCode(200).body("value", empty());
    }

    @Test
    void creatingASecurityGroupAnswersGraphsDefaultProperties() {
        Map<String, Object> body = securityGroup();
        body.put("description", "Group with designated owner and members");
        body.put("groupTypes", List.of());

        String id = given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(201)
                .contentType(containsString("application/json"))
                .body("'@odata.context'", is(GRAPH + "$metadata#groups/$entity"))
                .body("id", matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                .body("deletedDateTime", nullValue())
                .body("displayName", is("Operations " + run))
                .body("description", is("Group with designated owner and members"))
                .body("mailNickname", is("ops-" + run))
                .body("mailEnabled", is(false))
                .body("securityEnabled", is(true))
                .body("mail", nullValue())
                .body("groupTypes", empty())
                .body("proxyAddresses", empty())
                .body("resourceBehaviorOptions", empty())
                .body("resourceProvisioningOptions", empty())
                .body("onPremisesProvisioningErrors", empty())
                .body("isAssignableToRole", nullValue())
                .body("visibility", nullValue())
                .body("createdDateTime", matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"))
                .body("renewedDateTime", matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"))
                .body("securityIdentifier", startsWith("S-1-12-1-"))
                .extract().path("id");
        created.add(id);

        given().queryParam("$filter", "id eq '" + id + "'")
                .when().get("/v1.0/groups").then().statusCode(200)
                .body("value.displayName", contains("Operations " + run))
                .body("value.securityEnabled", contains(true));
    }

    @Test
    void createdGroupCanBeReadWithItsStoredProperties() {
        Map<String, Object> body = securityGroup();
        body.put("description", "A stored description");
        body.put("groupTypes", List.of("DynamicMembership"));
        body.put("visibility", "Private");
        Response createdResponse = given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(201).extract().response();
        String id = createdResponse.path("id");
        created.add(id);

        Map<String, Object> read = given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                .contentType(containsString("application/json")).extract().jsonPath().getMap("");
        assertEquals(createdResponse.jsonPath().getMap(""), read);
    }

    @Test
    void patch() {
        Map<String, Object> body = securityGroup();
        body.put("description", "Original description");
        body.put("preferredDataLocation", "EUR");
        body.put("members@odata.bind", List.of(GRAPH + "users/" + user));
        String id = create(body);
        String createdAt = given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                .extract().path("createdDateTime");
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("displayName", "Updated " + run);
        update.put("mailNickname", "updated-" + run);
        update.put("securityEnabled", false);
        update.put("visibility", "Private");
        update.put("description", null);

        given().contentType("application/json").body(update)
                .when().patch("/v1.0/groups/{id}", id).then().statusCode(204).body(emptyString());

        given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                .body("id", is(id))
                .body("displayName", is("Updated " + run))
                .body("mailNickname", is("updated-" + run))
                .body("securityEnabled", is(false))
                .body("preferredDataLocation", is("EUR"))
                .body("visibility", is("Private"))
                .body("description", nullValue())
                .body("mailEnabled", is(false))
                .body("createdDateTime", is(createdAt));
        assertTrue(store.links(TENANT, id, GraphDirectoryStore.MEMBERS).contains(user));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Private", "Public"})
    void patchVisibilityAcceptsSupportedValues(String visibility) {
        Map<String, Object> body = securityGroup();
        body.put("visibility", "Private");
        String id = create(body);
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("visibility", visibility);
        update.put("description", "42");
        given().contentType("application/json").body(update)
                .when().patch("/v1.0/groups/{id}", id).then().statusCode(204);
        given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                .body("visibility", equalTo(visibility))
                .body("description", is("42"));
    }

    @Test
    void patchInvalidPropertyIsRejected() {
        Map<String, Object> body = securityGroup();
        body.put("visibility", "Private");
        body.put("preferredDataLocation", "EUR");
        String id = create(body);
        Map<String, Object> nullDisplayName = new LinkedHashMap<>();
        nullDisplayName.put("displayName", null);
        List<Map<String, Object>> updates = List.of(
                nullDisplayName,
                Map.of("displayName", "Would change", "securityEnabled", "true"),
                Map.of("displayName", "Would change", "description", 42),
                Map.of("displayName", "Would change", "visibility", "HiddenMembership"),
                Map.of("displayName", "Would change", "mailNickname", "invalid.alias"),
                Map.of("displayName", "Would change", "preferredDataLocation", 42),
                Map.of("mailNickname", "invalid alias"),
                Map.of("id", "another-id"));
        for (Map<String, Object> update : updates) {
            given().contentType("application/json").body(update)
                    .when().patch("/v1.0/groups/{id}", id).then().statusCode(400)
                    .body("error.code", is("Request_BadRequest"));
            given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                    .body("displayName", is("Operations " + run))
                    .body("mailNickname", is("ops-" + run))
                    .body("description", nullValue())
                    .body("visibility", is("Private"))
                    .body("preferredDataLocation", is("EUR"))
                    .body("securityEnabled", is(true));
        }
    }

    @Test
    void patchInvalidRequestIsRejected() {
        String id = create(securityGroup());
        given().contentType("application/json").body("[1,2]")
                .when().patch("/v1.0/groups/{id}", id).then().statusCode(400)
                .body("error.code", is("Request_BadRequest"));
        given().when().get("/v1.0/groups/{id}", id).then().statusCode(200)
                .body("displayName", is("Operations " + run))
                .body("mailNickname", is("ops-" + run))
                .body("securityEnabled", is(true));
    }

    @Test
    void patchMissingGroupReturnsNotFound() {
        String id = UUID.randomUUID().toString();
        given().contentType("application/json").body("{\"displayName\":\"Updated\"}")
                .when().patch("/v1.0/groups/{id}", id).then().statusCode(404)
                .body("error.code", is("Request_ResourceNotFound"));
    }

    @Test
    void theSecurityIdentifierIsDerivedFromTheObjectIdAsEntraDoes() {
        // The pair Graph's group-post-groups reference shows for a created security group.
        assertEquals("S-1-12-1-567301463-1099937718-295959174-3827004813",
                GraphGroups.securityIdentifier("21d05557-b7b6-418f-86fa-a3118d751be4"));

        Response response = given().contentType("application/json").body(securityGroup())
                .when().post("/v1.0/groups").then().statusCode(201).extract().response();
        String id = response.path("id");
        created.add(id);
        assertEquals(GraphGroups.securityIdentifier(id), response.path("securityIdentifier"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"displayName", "mailNickname", "mailEnabled", "securityEnabled"})
    void eachRequiredPropertyMustBeSent(String property) {
        Map<String, Object> body = securityGroup();
        body.remove(property);
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.code", is("Request_BadRequest"))
                .body("error.message", is("A value is required for property '" + property + "' of resource 'Group'."));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void creatingAGroupWithANonStringDescriptionIsRejected() {
        Map<String, Object> body = securityGroup();
        body.put("description", 42);
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", is("Invalid value specified for property 'description' of resource 'Group'."));
        assertNoGroupNamed("Operations " + run);
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", "at@sign", "semi;colon", "(paren)", "comma,", "quote\"",
            "back\\slash", "[bracket]", "<angle>", "co:lon",
            "nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn", "ünicode", ""})
    void aMailNicknameOutsideGraphsAliasRulesIsRefused(String mailNickname) {
        Map<String, Object> body = securityGroup();
        body.put("mailNickname", mailNickname);
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", is("Invalid value specified for property 'mailNickname' of resource 'Group'."));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void aMailNicknameOfSixtyFourAllowedCharactersIsAccepted() {
        Map<String, Object> body = securityGroup();
        String nickname = ("ops_team-1.x!#$%&'*+=?^`{|}~" + "a".repeat(64)).substring(0, GraphGroups.MAX_MAIL_NICKNAME);
        body.put("mailNickname", nickname);
        String id = create(body);
        assertEquals(nickname, store.get(TENANT, DirectoryEntitySet.GROUPS, id).orElseThrow().text("mailNickname"));
    }

    @Test
    void aDisplayNameOverTwoHundredFiftySixCharactersAndNonBooleanFlagsAreRefused() {
        Map<String, Object> longName = securityGroup();
        longName.put("displayName", "d".repeat(GraphGroups.MAX_DISPLAY_NAME + 1));
        given().contentType("application/json").body(longName)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", is("Invalid value specified for property 'displayName' of resource 'Group'."));

        Map<String, Object> stringFlag = securityGroup();
        stringFlag.put("mailEnabled", "false");
        given().contentType("application/json").body(stringFlag)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", is("Invalid value specified for property 'mailEnabled' of resource 'Group'."));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void aMailEnabledGroupThatIsNotAMicrosoft365GroupIsRefused() {
        Map<String, Object> body = securityGroup();
        body.put("mailEnabled", true);
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.code", is("Request_BadRequest"))
                .body("error.message", startsWith("The service does not currently support writes of mail-enabled groups."));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void aBodyThatIsNotAJsonObjectIsABadRequest() {
        given().contentType("application/json").body("[1, 2]")
                .when().post("/v1.0/groups").then().statusCode(400).body("error.code", is("Request_BadRequest"));
        given().contentType("application/json").body("{not json")
                .when().post("/v1.0/groups").then().statusCode(400).body("error.code", is("Request_BadRequest"));
    }

    @Test
    void readOnlyPropertiesInTheBodyAreNotStored() {
        Map<String, Object> body = securityGroup();
        body.put("id", "11111111-2222-3333-4444-555555555555");
        body.put("mail", "ops@example.test");
        body.put("securityIdentifier", "S-1-12-1-1-2-3-4");
        String id = create(body);
        assertFalse(id.equals("11111111-2222-3333-4444-555555555555"));
        assertFalse(store.get(TENANT, DirectoryEntitySet.GROUPS, id).orElseThrow().props().has("mail"));
        assertFalse(store.get(TENANT, DirectoryEntitySet.GROUPS, id).orElseThrow().props().has("securityIdentifier"));
    }

    @Test
    void membersAndOwnersBoundOnCreateAreLinked() {
        Map<String, Object> body = securityGroup();
        body.put("members@odata.bind", List.of(GRAPH + "users/" + user, GRAPH + "directoryObjects/" + parent,
                GRAPH + "directoryObjects/" + servicePrincipal));
        body.put("owners@odata.bind", List.of(GRAPH + "users/" + user, GRAPH + "servicePrincipals/" + servicePrincipal));
        String id = create(body);

        given().queryParam("$filter", "id eq '" + id + "'").queryParam("$expand", "members")
                .when().get("/v1.0/groups").then().statusCode(200)
                .body("value[0].members.id", containsInAnyOrder(user, parent, servicePrincipal));
        assertEquals(List.of(user, servicePrincipal),
                List.copyOf(store.links(TENANT, id, GraphDirectoryStore.OWNERS)));
        given().contentType("application/json").body(Map.of("securityEnabledOnly", false))
                .when().post("/v1.0/users/" + user + "/getMemberGroups").then().statusCode(200)
                .body("value", hasItem(id));
    }

    @Test
    void aGroupCannotBeBoundAsAnOwner() {
        Map<String, Object> body = securityGroup();
        body.put("owners@odata.bind", List.of(GRAPH + "groups/" + parent));
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(404)
                .body("error.code", is("Request_ResourceNotFound"));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void aBindingToAMissingObjectCreatesNothing() {
        String missing = UUID.randomUUID().toString();
        Map<String, Object> body = securityGroup();
        body.put("members@odata.bind", List.of(GRAPH + "users/" + user, GRAPH + "directoryObjects/" + missing));
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(404)
                .body("error.code", is("Request_ResourceNotFound"))
                .body("error.message", containsString(missing));
        assertNoGroupNamed("Operations " + run);
        assertTrue(store.linkSources(TENANT, GraphDirectoryStore.MEMBERS, user).isEmpty());
    }

    @Test
    void moreThanTwentyBoundRelationshipsAreRefused() {
        List<String> members = new ArrayList<>();
        for (int i = 0; i < GraphGroups.MAX_BOUND_RELATIONSHIPS; i++) {
            members.add(GRAPH + "users/" + user);
        }
        Map<String, Object> body = securityGroup();
        body.put("members@odata.bind", members);
        body.put("owners@odata.bind", List.of(GRAPH + "users/" + user));
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", startsWith("A maximum of 20 relationships"));

        body.put("owners@odata.bind", "not-an-array");
        body.remove("members@odata.bind");
        given().contentType("application/json").body(body)
                .when().post("/v1.0/groups").then().statusCode(400)
                .body("error.message", is("owners@odata.bind must be an array of object references."));
        assertNoGroupNamed("Operations " + run);
    }

    @Test
    void deletingAGroupRemovesItAndItsMembershipInOtherGroups() {
        Map<String, Object> body = securityGroup();
        body.put("members@odata.bind", List.of(GRAPH + "users/" + user));
        String id = create(body);
        store.addLink(TENANT, parent, GraphDirectoryStore.MEMBERS, id);

        given().when().delete("/v1.0/groups/" + id).then().statusCode(204).body(emptyString());

        given().queryParam("$filter", "id eq '" + id + "'").when().get("/v1.0/groups").then().statusCode(200)
                .body("value", empty());
        assertFalse(store.links(TENANT, parent, GraphDirectoryStore.MEMBERS).contains(id));
        assertTrue(store.links(TENANT, id, GraphDirectoryStore.MEMBERS).isEmpty());
        given().contentType("application/json").body(Map.of("securityEnabledOnly", false))
                .when().post("/v1.0/users/" + user + "/getMemberGroups").then().statusCode(200)
                .body("value", not(hasItem(id)));
    }

    @Test
    void deletingAMissingGroupIsNotFound() {
        String id = create(securityGroup());
        given().when().delete("/v1.0/groups/" + id).then().statusCode(204);
        given().when().delete("/v1.0/groups/" + id).then().statusCode(404)
                .body("error.code", is("Request_ResourceNotFound"))
                .body("error.message", is("Resource '" + id
                        + "' does not exist or one of its queried reference-property objects are not present."));
    }
}
