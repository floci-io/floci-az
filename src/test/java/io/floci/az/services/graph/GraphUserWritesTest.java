package io.floci.az.services.graph;

import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.az.services.entra.SecretHasher;
import io.floci.core.json.CoreJackson;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GraphUserWritesTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String OTHER_TENANT = "different-tenant";

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String user = UUID.randomUUID().toString();
    private final String colleague = UUID.randomUUID().toString();
    private final String otherTenantUser = UUID.randomUUID().toString();
    private final String group = UUID.randomUUID().toString();
    private final String app = UUID.randomUUID().toString();
    private final List<String> created = new ArrayList<>();

    @Inject
    GraphDirectoryStore store;

    @BeforeEach
    void seed() {
        DirectoryObject seeded = GraphDirectoryStore.user(TENANT, user, "grady-" + run + "@example.test",
                "Grady " + run, mail());
        seeded.props().put("givenName", "Grady");
        seeded.props().put("internalToken", "must-not-be-returned");
        store.put(seeded);
        store.put(GraphDirectoryStore.user(TENANT, colleague, "colleague-" + run + "@example.test", "Colleague", null));
        store.put(GraphDirectoryStore.user(OTHER_TENANT, otherTenantUser, "other-" + run + "@example.test", "Other",
                mail()));
        store.put(GraphDirectoryStore.group(TENANT, group, "Readers " + run, true));
        store.addLink(TENANT, group, GraphDirectoryStore.MEMBERS, user);
        store.addLink(TENANT, group, GraphDirectoryStore.MEMBERS, colleague);
        store.addLink(TENANT, group, GraphDirectoryStore.OWNERS, user);
        store.put(GraphDirectoryStore.application(TENANT, app, UUID.randomUUID().toString(), "app " + run, List.of()));
        store.addLink(TENANT, app, GraphDirectoryStore.OWNERS, user);
    }

    @AfterEach
    void cleanUp() {
        created.forEach(id -> store.delete(TENANT, DirectoryEntitySet.USERS, id));
        store.delete(TENANT, DirectoryEntitySet.GROUPS, group);
        store.delete(TENANT, DirectoryEntitySet.APPLICATIONS, app);
        store.delete(TENANT, DirectoryEntitySet.USERS, user);
        store.delete(TENANT, DirectoryEntitySet.USERS, colleague);
        store.delete(OTHER_TENANT, DirectoryEntitySet.USERS, otherTenantUser);
    }

    @Test
    void listingUsersAnswersGraphsDefaultPropertiesInTheDefaultTenant() {
        given().when().get("/v1.0/users").then().statusCode(200)
                .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users"))
                .body("value.id", hasItems(user, colleague))
                .body("value.id", not(hasItem(otherTenantUser)))
                .body("value.find { it.id == '" + user + "' }.keySet()", contains("businessPhones", "displayName",
                        "givenName", "jobTitle", "mail", "mobilePhone", "officeLocation", "preferredLanguage",
                        "surname", "userPrincipalName", "id"))
                .body("value.find { it.id == '" + user + "' }.businessPhones", empty())
                .body("value.find { it.id == '" + user + "' }.givenName", is("Grady"))
                .body("value.find { it.id == '" + user + "' }.jobTitle", nullValue())
                .body("value.find { it.id == '" + colleague + "' }.mail", nullValue());
    }

    @Test
    void userLookupReturnsStoredDefaultPropertiesByIdOrPrincipalName() {
        for (String id : List.of(user, "GRADY-" + run + "@EXAMPLE.TEST")) {
            given().when().get("/v1.0/users/{id}", id).then().statusCode(200)
                    .contentType(containsString("application/json"))
                    .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users/$entity"))
                    .body("id", is(user))
                    .body("displayName", is("Grady " + run))
                    .body("givenName", is("Grady"))
                    .body("userPrincipalName", is("grady-" + run + "@example.test"))
                    .body("mail", is(mail()))
                    .body("businessPhones", empty())
                    .body("jobTitle", nullValue())
                    .body("$", not(hasKey("internalToken")));
        }
    }

    @Test
    void userLookupReturnsGraphNotFoundForMissingUsers() {
        for (String id : List.of(UUID.randomUUID().toString(), "missing-" + run + "@example.test", otherTenantUser, group)) {
            given().when().get("/v1.0/users/{id}", id).then().statusCode(404)
                    .contentType(containsString("application/json"))
                    .body("error.code", is("Request_ResourceNotFound"))
                    .body("error.message", is("Resource '" + id
                            + "' does not exist or one of its queried reference-property objects are not present."));
        }
    }

    @Test
    void mailEqualityFindsTheUserIgnoringCase() {
        given().queryParam("$filter", "mail eq '" + mail().toLowerCase() + "'")
                .when().get("/v1.0/users").then().statusCode(200)
                .body("value.id", contains(user))
                .body("value[0].mail", is(mail()));
        given().queryParam("$filter", "mail eq 'nobody-" + run + "@example.test'")
                .when().get("/v1.0/users").then().statusCode(200)
                .body("value", empty());
    }

    @Test
    void userPrincipalNameAndIdFiltersMatchToo() {
        given().queryParam("$filter", "userPrincipalName eq 'GRADY-" + run + "@example.test'")
                .when().get("/v1.0/users").then().statusCode(200).body("value.id", contains(user));
        given().queryParam("$filter", "id in ('" + user + "', '" + colleague + "')")
                .when().get("/v1.0/users").then().statusCode(200).body("value.id", containsInAnyOrder(user, colleague));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mail ne 'a'", "startswith(mail,'a')", "mail eq", "jobTitle eq 'a'",
            "mail eq 'a' or", "or mail eq 'a'", "mail eq 'a' or jobTitle eq 'b'", "mail eq 'a' and mail ne 'b'",
            "(mail eq 'a') or (mail eq 'b')", "not(mail eq 'a')"})
    void unsupportedUserFiltersAreABadRequest(String filter) {
        given().queryParam("$filter", filter).when().get("/v1.0/users").then().statusCode(400)
                .body("error.code", is("Request_BadRequest"));
    }

    @Test
    void orMatchesEitherComparisonAndBindsLooserThanAnd() {
        String principalName = "colleague-" + run + "@example.test";
        assertFilterFinds("mail eq '" + mail() + "' or userPrincipalName eq '" + mail() + "'", user);
        assertFilterFinds("mail eq '" + principalName + "' or userPrincipalName eq '" + principalName + "'", colleague);
        assertFilterFinds("id eq '" + user + "' or id eq '" + colleague + "'", user, colleague);
        assertFilterFinds("id eq '" + user + "' and displayName eq 'Colleague'");
        assertFilterFinds("id eq '" + user + "' or id eq '" + colleague + "' and displayName eq 'nobody'", user);
    }

    @Test
    void aConjunctionInsideAStringIsPartOfTheValue() {
        store.put(GraphDirectoryStore.user(TENANT, colleague, "colleague-" + run + "@example.test",
                "Sales or O'Brien and " + run, null));
        assertFilterFinds("displayName eq 'Sales or O''Brien and " + run + "'", colleague);
    }

    @Test
    void userTypeIsMemberUnlessSetAndIsAnsweredOnlyWhenSelected() {
        String guest = createGuest();

        assertEquals("Guest", userType(guest));
        assertEquals("Member", userType(user));
        given().when().get("/v1.0/users/{id}", guest).then().statusCode(200).body("$", not(hasKey("userType")));

        assertFilterFinds("userType eq 'Guest' and mail eq 'guest-" + run + "@partner.test'", guest);
        assertFilterFinds("userType eq 'Member' and mail eq 'guest-" + run + "@partner.test'");
        assertFilterFinds("userType eq 'member' and id in ('" + user + "', '" + guest + "')", user);
    }

    @Test
    void userTypeCanBeUpdated() {
        given().contentType("application/json").body(Map.of("userType", "Guest"))
                .when().patch("/v1.0/users/{id}", user).then().statusCode(204);
        assertEquals("Guest", userType(user));
        given().contentType("application/json").body(Map.of("jobTitle", "Analyst"))
                .when().patch("/v1.0/users/{id}", user).then().statusCode(204);
        assertEquals("Guest", userType(user));
    }

    @Test
    void theTypeAnnotationTheGraphSdksSendIsNotAProperty() {
        Map<String, Object> body = newUser(UUID.randomUUID().toString());
        body.put("@odata.type", "#microsoft.graph.user");
        String id = given().contentType("application/json").body(body)
                .when().post("/v1.0/users").then().statusCode(201).extract().path("id");
        created.add(id);
        given().contentType("application/json")
                .body(Map.of("@odata.type", "#microsoft.graph.user", "jobTitle", "Analyst"))
                .when().patch("/v1.0/users/{id}", id).then().statusCode(204);

        DirectoryObject stored = store.get(TENANT, DirectoryEntitySet.USERS, id).orElseThrow();
        assertEquals("Analyst", stored.text("jobTitle"));
        assertFalse(stored.props().has("@odata.type"));

        // A binding is not an annotation: it would link another object, which is not supported here.
        given().contentType("application/json").body(Map.of("manager@odata.bind", "https://graph.microsoft.com/v1.0/users/x"))
                .when().patch("/v1.0/users/{id}", id).then().statusCode(400);
    }

    @Test
    void anotherUserTypeIsRejected() {
        String message = "Invalid value specified for property 'userType' of resource 'User'.";
        for (String body : List.of("{\"userType\":\"Admin\"}", "{\"userType\":1}", "{\"userType\":null}")) {
            given().contentType("application/json").body(body).when().patch("/v1.0/users/{id}", user)
                    .then().statusCode(400).body("error.message", is(message));
        }
        Map<String, Object> body = newUser(UUID.randomUUID().toString());
        body.put("userType", "Admin");
        given().contentType("application/json").body(body).when().post("/v1.0/users")
                .then().statusCode(400).body("error.message", is(message));
    }

    @Test
    void selectAnswersOnlyTheNamedProperties() {
        // The lookup by address of an app that links its own account to a guest's.
        String guest = createGuest();
        String address = "guest-" + run + "@partner.test";
        given().queryParam("$filter", "mail eq '" + address + "' or userPrincipalName eq '" + address + "'")
                .queryParam("$select", "id,mail,userPrincipalName,userType").queryParam("$top", 10)
                .when().get("/v1.0/users").then().statusCode(200)
                .body("'@odata.context'",
                        is("https://graph.microsoft.com/v1.0/$metadata#users(id,mail,userPrincipalName,userType)"))
                .body("value", hasSize(1))
                .body("value[0].keySet()", contains("id", "mail", "userPrincipalName", "userType"))
                .body("value[0].id", is(guest))
                .body("value[0].userType", is("Guest"));

        given().queryParam("$select", " accountEnabled, mailNickname,accountEnabled")
                .when().get("/v1.0/users/{id}", guest).then().statusCode(200)
                .body("'@odata.context'",
                        is("https://graph.microsoft.com/v1.0/$metadata#users(accountEnabled,mailNickname)/$entity"))
                .body("size()", is(3))
                .body("accountEnabled", is(true))
                .body("mailNickname", is("new-" + run));
    }

    @Test
    void selectingEverythingAnswersTheDefaultProperties() {
        given().queryParam("$select", "*").when().get("/v1.0/users/{id}", user).then().statusCode(200)
                .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users(*)/$entity"))
                .body("id", is(user)).body("givenName", is("Grady")).body("$", not(hasKey("userType")));
        given().queryParam("$select", "*,userType").queryParam("$filter", "id eq '" + user + "'")
                .when().get("/v1.0/users").then().statusCode(200)
                .body("value[0].givenName", is("Grady")).body("value[0].userType", is("Member"));
    }

    @Test
    void aSelectedPropertyThatIsNotModelledIsLeftOut() {
        given().queryParam("$select", "id,department,passwordProfile,internalToken")
                .when().get("/v1.0/users/{id}", user).then().statusCode(200)
                .body("keySet()", contains("@odata.context", "id"))
                .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users(id)/$entity"));
        given().queryParam("$select", "not a (property").queryParam("$filter", "id eq '" + user + "'")
                .when().get("/v1.0/users").then().statusCode(200)
                .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users()"))
                .body("value[0].size()", is(0));
    }

    @Test
    void create() {
        String password = UUID.randomUUID().toString();
        Map<String, Object> body = newUser(password);
        body.put("givenName", "New");
        body.put("businessPhones", List.of("+1 425 555 0109"));
        body.put("mail", null);
        body.put("id", "client-supplied-id");
        body.put("@odata.context", "client-supplied-context");
        body.put("createdDateTime", "client-supplied-date");
        body.put("deletedDateTime", "client-supplied-date");
        String id = given().contentType("application/json").body(body)
                .when().post("/v1.0/users").then().statusCode(201)
                .contentType(containsString("application/json"))
                .body("'@odata.context'", is("https://graph.microsoft.com/v1.0/$metadata#users/$entity"))
                .body("id", matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                .body("displayName", is("New user " + run))
                .body("userPrincipalName", is("new-" + run + "@example.test"))
                .body("givenName", is("New"))
                .body("businessPhones", contains("+1 425 555 0109"))
                .body("$", not(hasKey("passwordProfile")))
                .extract().path("id");
        created.add(id);

        given().when().get("/v1.0/users/{id}", id).then().statusCode(200)
                .body("displayName", is("New user " + run))
                .body("$", not(hasKey("passwordProfile")));
        DirectoryObject stored = store.get(TENANT, DirectoryEntitySet.USERS, id).orElseThrow();
        assertEquals("new-" + run, stored.text("mailNickname"));
        assertFalse(stored.props().has("id"));
        assertFalse(stored.props().has("@odata.context"));
        assertFalse(stored.props().has("createdDateTime"));
        assertFalse(stored.props().has("deletedDateTime"));
        assertFalse(stored.props().path("passwordProfile").has("password"));
        assertTrue(passwordMatches(stored, password));
    }

    @Test
    void createInvalidRequestIsRejected() {
        String password = UUID.randomUUID().toString();
        for (String property : List.of("accountEnabled", "displayName", "mailNickname", "userPrincipalName",
                "passwordProfile")) {
            Map<String, Object> body = newUser(password);
            body.remove(property);
            given().contentType("application/json").body(body)
                    .when().post("/v1.0/users").then().statusCode(400)
                    .body("error.code", is("Request_BadRequest"))
                    .body("error.message", is("A value is required for property '" + property + "' of resource 'User'."));
        }
        Map<String, Object> duplicate = newUser(password);
        duplicate.put("userPrincipalName", "GRADY-" + run + "@EXAMPLE.TEST");
        Map<String, Object> invalidProfile = newUser(password);
        invalidProfile.put("passwordProfile", Map.of("forceChangePasswordNextSignIn", false));
        Map<String, Object> unsupported = newUser(password);
        unsupported.put("identities", List.of());
        Map<String, Object> blankMail = newUser(password);
        blankMail.put("mail", " ");
        for (Map<String, Object> body : List.of(duplicate, invalidProfile, unsupported, blankMail)) {
            given().contentType("application/json").body(body)
                    .when().post("/v1.0/users").then().statusCode(400)
                    .body("error.code", is("Request_BadRequest"));
        }
        given().contentType("application/json").body("[1,2]")
                .when().post("/v1.0/users").then().statusCode(400)
                .body("error.code", is("Request_BadRequest"));
        given().queryParam("$filter", "userPrincipalName eq 'new-" + run + "@example.test'")
                .when().get("/v1.0/users").then().statusCode(200).body("value", empty());
        given().when().get("/v1.0/users/{id}", "grady-" + run + "@example.test").then().statusCode(200)
                .body("id", is(user));
    }

    @Test
    void patch() {
        String oldPrincipal = "grady-" + run + "@example.test";
        String newPrincipal = "updated-" + run + "@example.test";
        String password = UUID.randomUUID().toString();
        DirectoryObject original = store.get(TENANT, DirectoryEntitySet.USERS, user).orElseThrow();
        original.props().put("jobTitle", "Original title");
        store.put(original);
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("displayName", "Updated " + run);
        update.put("userPrincipalName", newPrincipal);
        update.put("mobilePhone", "+1 425 555 0110");
        update.put("businessPhones", List.of("+1 425 555 0109"));
        update.put("accountEnabled", false);
        update.put("passwordProfile", Map.of("password", password));
        update.put("jobTitle", null);

        given().contentType("application/json").body(update)
                .when().patch("/v1.0/users/{id}", oldPrincipal.toUpperCase(Locale.ROOT)).then().statusCode(204)
                .body(emptyString());

        given().when().get("/v1.0/users/{id}", newPrincipal.toUpperCase(Locale.ROOT)).then().statusCode(200)
                .body("id", is(user))
                .body("displayName", is("Updated " + run))
                .body("userPrincipalName", is(newPrincipal))
                .body("mobilePhone", is("+1 425 555 0110"))
                .body("jobTitle", nullValue())
                .body("businessPhones", contains("+1 425 555 0109"))
                .body("givenName", is("Grady"))
                .body("mail", is(mail()))
                .body("$", not(hasKey("internalToken")));
        given().when().get("/v1.0/users/{id}", oldPrincipal).then().statusCode(404);
        DirectoryObject stored = store.get(TENANT, DirectoryEntitySet.USERS, user).orElseThrow();
        assertEquals(original.created(), stored.created());
        assertEquals("must-not-be-returned", stored.text("internalToken"));
        assertFalse(stored.props().path("accountEnabled").asBoolean());
        assertTrue(passwordMatches(stored, password));
        assertTrue(store.links(TENANT, group, GraphDirectoryStore.MEMBERS).containsAll(List.of(user, colleague)));
        assertTrue(store.links(TENANT, group, GraphDirectoryStore.OWNERS).contains(user));
        assertTrue(store.links(TENANT, app, GraphDirectoryStore.OWNERS).contains(user));
    }

    @Test
    void patchPasswordUpdatesOnlyThePasswordAndPreservesExistingFlags() {
        DirectoryObject original = store.get(TENANT, DirectoryEntitySet.USERS, user).orElseThrow();
        original.props().putObject("passwordProfile").put("password", UUID.randomUUID().toString())
                .put("forceChangePasswordNextSignIn", true)
                .put("forceChangePasswordNextSignInWithMfa", false);
        store.put(original);
        String password = UUID.randomUUID().toString();

        given().contentType("application/json").body(Map.of("passwordProfile", Map.of("password", password)))
                .when().patch("/v1.0/users/{id}", user).then().statusCode(204);

        DirectoryObject stored = store.get(TENANT, DirectoryEntitySet.USERS, user).orElseThrow();
        assertTrue(stored.props().path("passwordProfile").path("forceChangePasswordNextSignIn").asBoolean());
        assertFalse(stored.props().path("passwordProfile")
                .path("forceChangePasswordNextSignInWithMfa").asBoolean());
        assertTrue(passwordMatches(stored, password));
    }

    @Test
    void patchInvalidPropertyIsRejected() {
        Map<String, Object> nullDisplayName = new LinkedHashMap<>();
        nullDisplayName.put("displayName", null);
        List<Map<String, Object>> updates = List.of(
                nullDisplayName,
                Map.of("displayName", "Would change", "jobTitle", 42),
                Map.of("passwordProfile", Map.of("forceChangePasswordNextSignIn", true), "jobTitle", 42),
                Map.of("userPrincipalName", "COLLEAGUE-" + run + "@EXAMPLE.TEST"),
                Map.of("userPrincipalName", ""),
                Map.of("mail", ""),
                Map.of("displayName", "a".repeat(257)),
                Map.of("mailNickname", "a".repeat(65)),
                Map.of("businessPhones", List.of("one", "two")),
                Map.of("accountEnabled", "false"),
                Map.of("id", "another-id"),
                Map.of("passwordProfile", Map.of("secretHash", "not-writable")),
                Map.of("passwordProfile", Map.of("password", "")),
                Map.of("passwordProfile", Map.of("forceChangePasswordNextSignIn", "true")));
        for (Map<String, Object> update : updates) {
            given().contentType("application/json").body(update)
                    .when().patch("/v1.0/users/{id}", user).then().statusCode(400)
                    .body("error.code", is("Request_BadRequest"));
            given().when().get("/v1.0/users/{id}", user).then().statusCode(200)
                    .body("displayName", is("Grady " + run))
                    .body("userPrincipalName", is("grady-" + run + "@example.test"))
                    .body("mail", is(mail()));
        }
        given().when().get("/v1.0/users/{id}", "colleague-" + run + "@example.test").then().statusCode(200)
                .body("id", is(colleague));
    }

    @Test
    void patchReportsRequiredAndInvalidValues() {
        for (String property : List.of("displayName", "mailNickname", "userPrincipalName", "accountEnabled",
                "businessPhones", "mail", "passwordProfile")) {
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(property, null);
            given().contentType("application/json").body(update)
                    .when().patch("/v1.0/users/{id}", user).then().statusCode(400)
                    .body("error.message", is("A value is required for property '" + property + "' of resource 'User'."));
        }
        given().contentType("application/json").body(Map.of("displayName", ""))
                .when().patch("/v1.0/users/{id}", user).then().statusCode(400)
                .body("error.message", is("Invalid value specified for property 'displayName' of resource 'User'."));
    }

    @Test
    void patchInvalidRequestIsRejected() {
        for (String body : List.of("[1,2]", "{\"displayName\":")) {
            given().contentType("application/json").body(body)
                    .when().patch("/v1.0/users/{id}", user).then().statusCode(400)
                    .body("error.code", is("Request_BadRequest"));
        }
        given().when().get("/v1.0/users/{id}", user).then().statusCode(200)
                .body("displayName", is("Grady " + run));
    }

    @Test
    void patchMissingUserReturnsNotFound() {
        for (String id : List.of(UUID.randomUUID().toString(), "missing-" + run + "@example.test", otherTenantUser, group)) {
            given().contentType("application/json").body(Map.of("displayName", "Updated"))
                    .when().patch("/v1.0/users/{id}", id).then().statusCode(404)
                    .body("error.code", is("Request_ResourceNotFound"))
                    .body("error.message", is("Resource '" + id
                            + "' does not exist or one of its queried reference-property objects are not present."));
        }
    }

    @Test
    void deletingAUserRemovesItsMembershipsAndOwnerships() {
        given().when().delete("/v1.0/users/" + user).then().statusCode(204).body(emptyString());

        given().queryParam("$filter", "id eq '" + user + "'").when().get("/v1.0/users").then().statusCode(200)
                .body("value", empty());
        assertFalse(store.links(TENANT, group, GraphDirectoryStore.MEMBERS).contains(user));
        assertTrue(store.links(TENANT, group, GraphDirectoryStore.MEMBERS).contains(colleague));
        assertTrue(store.links(TENANT, group, GraphDirectoryStore.OWNERS).isEmpty());
        assertTrue(store.links(TENANT, app, GraphDirectoryStore.OWNERS).isEmpty());
        given().contentType("application/json").body(Map.of("securityEnabledOnly", false))
                .when().post("/v1.0/users/" + user + "/getMemberGroups").then().statusCode(404);
        assertTrue(store.get(OTHER_TENANT, DirectoryEntitySet.USERS, otherTenantUser).isPresent());
    }

    @Test
    void aUserCanBeDeletedByUserPrincipalName() {
        given().when().delete("/v1.0/users/Colleague-" + run + "@example.test").then().statusCode(204);
        assertTrue(store.get(TENANT, DirectoryEntitySet.USERS, colleague).isEmpty());
        assertTrue(store.get(TENANT, DirectoryEntitySet.USERS, user).isPresent());
    }

    @Test
    void deletingAMissingUserIsNotFound() {
        String missing = UUID.randomUUID().toString();
        given().when().delete("/v1.0/users/" + missing).then().statusCode(404)
                .body("error.code", is("Request_ResourceNotFound"))
                .body("error.message", is("Resource '" + missing
                        + "' does not exist or one of its queried reference-property objects are not present."));
        given().when().delete("/v1.0/users/" + otherTenantUser).then().statusCode(404);
    }

    private String mail() {
        return "Grady." + run + "@Example.test";
    }

    private String createGuest() {
        Map<String, Object> body = newUser(UUID.randomUUID().toString());
        body.put("userPrincipalName", "guest-" + run + "_partner.test#EXT#@example.test");
        body.put("mail", "guest-" + run + "@partner.test");
        body.put("userType", "Guest");
        String id = given().contentType("application/json").body(body)
                .when().post("/v1.0/users").then().statusCode(201).extract().path("id");
        created.add(id);
        return id;
    }

    private static String userType(String id) {
        return given().queryParam("$select", "userType").when().get("/v1.0/users/{id}", id)
                .then().statusCode(200).extract().path("userType");
    }

    private static void assertFilterFinds(String filter, String... ids) {
        given().queryParam("$filter", filter).when().get("/v1.0/users").then().statusCode(200)
                .body("value.id", containsInAnyOrder(ids));
    }

    private Map<String, Object> newUser(String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accountEnabled", true);
        body.put("displayName", "New user " + run);
        body.put("mailNickname", "new-" + run);
        body.put("userPrincipalName", "new-" + run + "@example.test");
        body.put("passwordProfile", Map.of("password", password, "forceChangePasswordNextSignIn", false));
        return body;
    }

    private boolean passwordMatches(DirectoryObject object, String password) {
        SecretHasher.SecretHash hash = CoreJackson.jsonMapper().treeToValue(
                object.props().path("passwordProfile").path(GraphDirectoryStore.SECRET_HASH),
                SecretHasher.SecretHash.class);
        return SecretHasher.matches(hash, password);
    }
}
