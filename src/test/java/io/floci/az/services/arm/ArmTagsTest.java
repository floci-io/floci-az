package io.floci.az.services.arm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * The {@code Microsoft.Resources} tags API. The answers follow {@code Tags_*} at 2025-04-01 and the az CLI's recorded
 * Azure answers ({@code test_tag_update_resource.yaml}, {@code test_tag_scenario.yaml}): every write at a scope answers
 * 200 with the TagsResource, a delete at a scope 200 with no body, and a tag name 201 when created, 200 when deleted
 * and 204 when there was none.
 */
@QuarkusTest
class ArmTagsTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String SUB = "test-sub-tags";
    private static final String SUB_SCOPE = "/subscriptions/" + SUB;
    private static final String RG_SCOPE = SUB_SCOPE + "/resourceGroups/rg-tags";
    private static final String VAULT_SCOPE = RG_SCOPE + "/providers/Microsoft.KeyVault/vaults/kv-tags";
    private static final String TAGS = "/providers/Microsoft.Resources/tags/default";
    private static final String POLICY_API = "?api-version=2025-03-01";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"location\":\"eastus\",\"tags\":{\"env\":\"dev\"}}")
            .when().put(RG_SCOPE + "?api-version=2021-04-01")
            .then().statusCode(201);
    }

    @Test
    void aPutAtAResourceGroupReplacesTheGroupsOwnTags() {
        given().contentType("application/json").body("{\"properties\":{\"tags\":{\"team\":\"core\"}}}")
            .when().put(RG_SCOPE + TAGS + API)
            .then().statusCode(200)
            .header("Location", nullValue())
            .body("id", equalTo(RG_SCOPE + TAGS))
            .body("name", equalTo("default"))
            .body("type", equalTo("Microsoft.Resources/tags"))
            .body("properties.tags.team", equalTo("core"))
            .body("properties.tags", not(hasKey("env")));

        given().when().get(RG_SCOPE + "?api-version=2021-04-01")
            .then().statusCode(200)
            .body("tags.team", equalTo("core"))
            .body("tags", not(hasKey("env")));
        given().when().get(RG_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("properties.tags.team", equalTo("core"));
    }

    @Test
    void aPatchMergesReplacesAndDeletesAsItsOperationSays() {
        patch(RG_SCOPE, "Merge", "{\"owner\":\"a\",\"ENV\":\"prod\"}")
            .body("properties.tags.owner", equalTo("a"))
            .body("properties.tags.ENV", equalTo("prod"))
            .body("properties.tags", not(hasKey("env")));

        patch(RG_SCOPE, "Delete", "{\"owner\":\"someone-else\",\"env\":\"\"}")
            .body("properties.tags.owner", equalTo("a"))
            .body("properties.tags", not(hasKey("ENV")));

        patch(RG_SCOPE, "Replace", "{\"only\":\"this\"}")
            .body("properties.tags.only", equalTo("this"))
            .body("properties.tags", not(hasKey("owner")));
    }

    @Test
    void aPatchWithoutAKnownOperationIsInvalidRequestContent() {
        given().contentType("application/json").body("{\"operation\":\"Upsert\",\"properties\":{\"tags\":{}}}")
            .when().patch(RG_SCOPE + TAGS + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));
    }

    @Test
    void aDeleteAtAScopeRemovesEveryTagAndAnswersWithNoBody() {
        given().when().delete(RG_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body(emptyString());

        given().when().get(RG_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("properties.tags", anEmptyMap());
    }

    @Test
    void aMalformedPutIsInvalidRequestContentAndKeepsTheTags() {
        given().contentType("application/json").body("{\"properties\":{\"tags\":")
            .when().put(RG_SCOPE + TAGS + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));

        given().when().get(RG_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("properties.tags.env", equalTo("dev"));
    }

    /**
     * A policy that requires a tag must not refuse a tags write that keeps it: the tags resource carries its tags
     * under {@code properties.tags}, so it is not judged itself, and the resource is judged when the tags reach it.
     */
    @Test
    void aPolicyRequiringATagDoesNotRefuseATagsWriteThatKeepsIt() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"tags\":{\"team\":\"core\"},\"properties\":{\"tenantId\":"
                + "\"00000000-0000-0000-0000-000000000002\",\"sku\":{\"family\":\"A\",\"name\":\"standard\"},"
                + "\"accessPolicies\":[]}}")
            .when().put(VAULT_SCOPE + "?api-version=2023-02-01")
            .then().statusCode(anyOf(equalTo(200), equalTo(201)));
        String definition = SUB_SCOPE + "/providers/Microsoft.Authorization/policyDefinitions/require-team";
        given().contentType("application/json").body("""
                {"properties": {"mode": "All", "policyRule": {
                  "if": {"field": "tags['team']", "exists": "false"},
                  "then": {"effect": "deny"}}}}""")
            .when().put(definition + POLICY_API).then().statusCode(201);
        given().contentType("application/json")
            .body("{\"properties\": {\"policyDefinitionId\": \"" + definition + "\"}}")
            .when().put(VAULT_SCOPE + "/providers/Microsoft.Authorization/policyAssignments/require-team" + POLICY_API)
            .then().statusCode(201);

        patch(VAULT_SCOPE, "Merge", "{\"owner\":\"a\"}")
            .body("properties.tags.team", equalTo("core"))
            .body("properties.tags.owner", equalTo("a"));
    }

    @Test
    void theTagsOfAResourceGroupThatDoesNotExistAreResourceGroupNotFound() {
        given().when().get(SUB_SCOPE + "/resourceGroups/rg-missing" + TAGS + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceGroupNotFound"));
    }

    @Test
    void subscriptionTagsAreEchoedOnTheSubscription() {
        given().when().get(SUB_SCOPE + "?api-version=2022-12-01")
            .then().statusCode(200)
            .body("$", not(hasKey("tags")));

        given().contentType("application/json").body("{\"properties\":{\"tags\":{\"costCenter\":\"42\"}}}")
            .when().put(SUB_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("id", equalTo(SUB_SCOPE + TAGS))
            .body("properties.tags.costCenter", equalTo("42"));

        given().when().get(SUB_SCOPE + "?api-version=2022-12-01")
            .then().statusCode(200)
            .body("tags.costCenter", equalTo("42"));
    }

    @Test
    void aResourcesTagsAreReadAndWrittenThroughTheResource() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"tags\":{\"env\":\"dev\"},\"properties\":{\"tenantId\":"
                + "\"00000000-0000-0000-0000-000000000002\",\"sku\":{\"family\":\"A\",\"name\":\"standard\"},"
                + "\"accessPolicies\":[]}}")
            .when().put(VAULT_SCOPE + "?api-version=2023-02-01")
            .then().statusCode(anyOf(equalTo(200), equalTo(201)));

        given().when().get(VAULT_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("id", equalTo(VAULT_SCOPE + TAGS))
            .body("properties.tags.env", equalTo("dev"));

        patch(VAULT_SCOPE, "Merge", "{\"team\":\"core\"}")
            .body("properties.tags.env", equalTo("dev"))
            .body("properties.tags.team", equalTo("core"));

        given().when().get(VAULT_SCOPE + "?api-version=2023-02-01")
            .then().statusCode(200)
            .body("tags.env", equalTo("dev"))
            .body("tags.team", equalTo("core"))
            .body("properties.sku.name", equalTo("standard"));
    }

    @Test
    void theTagsOfAResourceThatDoesNotExistAreNotFound() {
        given().when().get(RG_SCOPE + "/providers/Microsoft.KeyVault/vaults/kv-missing" + TAGS + API)
            .then().statusCode(404);
    }

    @Test
    void aPredefinedTagNameIsCreatedOnceAndListedWithItsValues() {
        given().when().put(SUB_SCOPE + "/tagNames/release" + API)
            .then().statusCode(201)
            .body("id", equalTo(SUB_SCOPE + "/tagNames/release"))
            .body("tagName", equalTo("release"))
            .body("count.type", equalTo("Total"))
            .body("count.value", equalTo(0))
            .body("values.size()", equalTo(0));
        given().when().put(SUB_SCOPE + "/tagNames/RELEASE" + API)
            .then().statusCode(200)
            .body("tagName", equalTo("release"));

        given().when().put(SUB_SCOPE + "/tagNames/release/tagValues/v1" + API)
            .then().statusCode(201)
            .body("id", equalTo(SUB_SCOPE + "/tagNames/release/tagValues/v1"))
            .body("tagValue", equalTo("v1"))
            .body("count.value", equalTo(0));

        given().when().get(SUB_SCOPE + "/tagNames" + API)
            .then().statusCode(200)
            .body("value.find { it.tagName == 'release' }.values.tagValue", hasItem("v1"))
            .body("value.find { it.tagName == 'env' }.count.value", equalTo(1))
            .body("value.find { it.tagName == 'env' }.values[0].tagValue", equalTo("dev"));
    }

    @Test
    void deletingATagNameAnswers200WhenItExistedAnd204WhenItDidNot() {
        given().when().put(SUB_SCOPE + "/tagNames/release/tagValues/v1" + API).then().statusCode(201);

        given().when().delete(SUB_SCOPE + "/tagNames/release/tagValues/v1" + API).then().statusCode(200);
        given().when().delete(SUB_SCOPE + "/tagNames/release/tagValues/v1" + API).then().statusCode(204);
        given().when().delete(SUB_SCOPE + "/tagNames/release" + API).then().statusCode(200);
        given().when().delete(SUB_SCOPE + "/tagNames/release" + API).then().statusCode(204);
    }

    @Test
    void mergesAtOneScopeAtOnceKeepEveryChange() throws Exception {
        int writers = 16;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<Integer>> statuses = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                String body = "{\"operation\":\"Merge\",\"properties\":{\"tags\":{\"k" + i + "\":\"v\"}}}";
                statuses.add(pool.submit(() -> given().contentType("application/json").body(body)
                    .when().patch(SUB_SCOPE + TAGS + API).then().extract().statusCode()));
            }
            for (Future<Integer> status : statuses) {
                assertEquals(200, status.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        given().when().get(SUB_SCOPE + TAGS + API)
            .then().statusCode(200)
            .body("properties.tags.size()", equalTo(writers));
    }

    @Test
    void aNameSpelledTwiceOnOneScopeCountsOnce() {
        given().contentType("application/json").body("{\"properties\":{\"tags\":{\"Team\":\"a\",\"team\":\"a\"}}}")
            .when().put(SUB_SCOPE + TAGS + API)
            .then().statusCode(200);

        given().when().get(SUB_SCOPE + "/tagNames" + API)
            .then().statusCode(200)
            .body("value.find { it.tagName.toLowerCase() == 'team' }.count.value", equalTo(1))
            .body("value.find { it.tagName.toLowerCase() == 'team' }.values[0].count.value", equalTo(1));
    }

    /** An Event Grid topic is left out of the default resource listings, but its tags are in use all the same. */
    @Test
    void theTagsOfAResourceLeftOutOfTheDefaultListingsCount() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"tags\":{\"eg-only\":\"yes\"},\"properties\":{}}")
            .when().put(RG_SCOPE + "/providers/Microsoft.EventGrid/topics/topic-tags?api-version=2025-02-15")
            .then().statusCode(anyOf(equalTo(200), equalTo(201)));

        given().when().get(SUB_SCOPE + "/tagNames" + API)
            .then().statusCode(200)
            .body("value.find { it.tagName == 'eg-only' }.count.value", equalTo(1));
    }

    private static ValidatableResponse patch(String scope, String operation, String tags) {
        return given().contentType("application/json")
            .body("{\"operation\":\"" + operation + "\",\"properties\":{\"tags\":" + tags + "}}")
            .when().patch(scope + TAGS + API)
            .then().statusCode(200);
    }
}
