package io.floci.az.services.search;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Index aliases on the search data plane: the {@code /aliases} operations of the data-plane spec ({@code 2026-04-01}),
 * with the answers and texts of the SDK test recordings (Java {@code SearchAliasTests}, Python
 * {@code test_search_index_client_aliases_live}).
 */
@QuarkusTest
@DisplayName("Azure AI Search: index aliases")
class SearchAliasesTest {

    private static final String SERVICE = "aliassvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2026-04-01";

    @BeforeEach
    void twoIndexes() {
        given().post("/_floci/state/reset").then().statusCode(200);
        for (String index : new String[]{"one", "two"}) {
            given().contentType("application/json").body("{\"name\": \"" + index + "\", \"fields\": [{\"name\":"
                    + " \"id\", \"type\": \"Edm.String\", \"key\": true}, {\"name\": \"title\", \"type\":"
                    + " \"Edm.String\"}]}").when().post(BASE + "/indexes" + API).then().statusCode(201);
        }
    }

    private static Response create(String name, String indexes) {
        return given().contentType("application/json").body("{\"name\": \"" + name + "\", \"indexes\": [" + indexes
                + "]}").when().post(BASE + "/aliases" + API);
    }

    private static Response put(String name, String indexes) {
        return given().contentType("application/json").header("Prefer", "return=representation")
                .body("{\"name\": \"" + name + "\", \"indexes\": [" + indexes + "]}")
                .when().put(BASE + "/aliases('" + name + "')" + API);
    }

    @Test
    void anAliasIsCreatedReadListedUpdatedAndDeletedWithNoEtag() {
        create("my-alias", "\"one\"").then().statusCode(201)
            .header("Location", endsWith(BASE + "/aliases('my-alias')?api-version=2026-04-01"))
            .header("ETag", nullValue())
            .body("keySet()", contains("@odata.context", "name", "indexes"))
            .body("'@odata.context'", endsWith(BASE + "/$metadata#aliases/$entity"))
            .body("indexes", contains("one"));
        create("another", "\"one\"").then().statusCode(201);
        given().when().get(BASE + "/aliases('my-alias')" + API).then().statusCode(200)
            .body("name", equalTo("my-alias")).body("$", not(hasKey("@odata.etag")));
        given().when().get(BASE + "/aliases" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE + "/$metadata#aliases"))
            .body("value.name", contains("another", "my-alias"));

        put("my-alias", "\"two\"").then().statusCode(200).body("indexes", contains("two"));
        put("third", "\"two\"").then().statusCode(201);

        given().when().delete(BASE + "/aliases('my-alias')" + API).then().statusCode(204);
        given().when().get(BASE + "/aliases('my-alias')" + API).then().statusCode(404)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("The index alias needs to be a valid alias. Alias – 'my-alias' cannot"
                    + " be found within the search service – '" + SERVICE + "'. Learn more at"
                    + " https://learn.microsoft.com/en-us/rest/api/searchservice/aliases/get"))
            .body("error.details[0].code", equalTo("IndexAliasNotFoundInService"));
        given().when().delete(BASE + "/aliases('my-alias')" + API).then().statusCode(404)
            .body("error.message", endsWith("/aliases/delete"));
        // An alias is not an index for index management.
        given().when().get(BASE + "/indexes('another')" + API).then().statusCode(404);
    }

    @Test
    void anAliasBreakingTheRulesIsRefusedAsRecorded() {
        create("--invalid--alias-name", "\"one\"").then().statusCode(400)
            .body("error.code", equalTo("InvalidName"))
            .body("error.message", equalTo("The request is invalid. Details: alias : Index alias name must only"
                    + " contain lowercase letters, digits or dashes, cannot start or end with dashes and is limited to"
                    + " 128 characters."))
            .body("error.details[0].code", equalTo("InvalidIndexAliasName"));
        create("my-alias", "\"one\", \"two\"").then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.message", equalTo("Index alias was not valid for creation."))
            .body("error.details[0].code", equalTo("InvalidIndexAliasMapping"))
            .body("error.details[0].message", equalTo("An index alias can be mapped to a single index within the"
                    + " search service. Alias - 'my-alias' is being mapped to more than one index within the search"
                    + " service - '" + SERVICE + "'. Learn more at"
                    + " https://learn.microsoft.com/en-us/rest/api/searchservice/aliases/create-or-update"));
        create("my-alias", "\"nosuch\"").then().statusCode(400)
            .body("error.details[0].message", equalTo("An index alias can be created on an existing index. Index"
                    + " – 'nosuch' was not found within the search service – '" + SERVICE + "'. Learn more"
                    + " at https://learn.microsoft.com/en-us/rest/api/searchservice/aliases/create-or-update"));
        create("my-alias", "\"one\"").then().statusCode(201);
        create("my-alias", "\"two\"").then().statusCode(400)
            .body("error.code", equalTo("ResourceNameAlreadyInUse"))
            .body("error.details[0].code", equalTo("CannotCreateExistingIndexAlias"))
            .body("error.message", equalTo("An index alias cannot have the same name as another alias within the"
                    + " search service. Alias – 'my-alias' already exists within the search service – '"
                    + SERVICE + "'. If this is intended to be an update request on an existing alias, use PUT. Learn"
                    + " more at https://learn.microsoft.com/en-us/rest/api/searchservice/aliases/create-or-update"));
        // Only a wildcard condition can match, as no ETag is ever answered.
        given().contentType("application/json").header("If-None-Match", "*")
                .body("{\"name\": \"my-alias\", \"indexes\": [\"two\"]}")
                .when().put(BASE + "/aliases('my-alias')" + API).then().statusCode(412);
        given().header("If-Match", "*").when().delete(BASE + "/aliases('nosuch')" + API).then().statusCode(412);
    }

    @Test
    void anIndexAnAliasMapsToCannotBeDeleted() {
        create("my-alias", "\"one\"").then().statusCode(201);
        String message = "The index 'one' in service '" + SERVICE + "' cannot be deleted because the following"
                + " alias(es) map to it: 'my-alias'. Please update the alias(es) to map to a different index or delete"
                + " them before trying again.";
        given().when().delete(BASE + "/indexes('one')" + API).then().statusCode(400)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo(message))
            .body("error.details[0].code", equalTo("CannotDeleteIndex"));
        put("my-alias", "\"two\"").then().statusCode(200);
        given().when().delete(BASE + "/indexes('one')" + API).then().statusCode(204);
    }

    @Test
    void anAliasStandsForItsIndexOnTheDocumentOperations() {
        create("current", "\"one\"").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"value\": [{\"@search.action\": \"upload\", \"id\": \"1\", \"title\": \"first\"}]}")
                .when().post(BASE + "/indexes('current')/docs/search.index" + API).then().statusCode(200);
        given().when().get(BASE + "/indexes('one')/docs('1')" + API).then().statusCode(200)
            .body("title", equalTo("first"));
        given().when().get(BASE + "/indexes('current')/docs/$count" + API).then().statusCode(200)
            .body(equalTo("1"));

        put("current", "\"two\"").then().statusCode(200);
        given().when().get(BASE + "/indexes('current')/docs('1')" + API).then().statusCode(404);
    }

    @Test
    void theServiceStatisticsCountTheAliasesAndAResetForgetsThem() {
        create("a", "\"one\"").then().statusCode(201);
        create("b", "\"two\"").then().statusCode(201);
        given().when().get(BASE + "/servicestats" + API).then().statusCode(200)
            .body("counters.aliasesCount.usage", equalTo(2));
        given().post("/_floci/state/reset").then().statusCode(200);
        given().when().get(BASE + "/aliases" + API).then().statusCode(200).body("value", empty());
    }
}
