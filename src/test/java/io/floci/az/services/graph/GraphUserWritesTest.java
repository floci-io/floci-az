package io.floci.az.services.graph;

import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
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

    @Inject
    GraphDirectoryStore store;

    private String mail() {
        return "Grady." + run + "@Example.test";
    }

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
            "mail eq 'a' or mail eq 'b'"})
    void unsupportedUserFiltersAreABadRequest(String filter) {
        given().queryParam("$filter", filter).when().get("/v1.0/users").then().statusCode(400)
                .body("error.code", is("Request_BadRequest"));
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
}
