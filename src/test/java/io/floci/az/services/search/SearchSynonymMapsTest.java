package io.floci.az.services.search;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Synonym maps on the search data plane. The answers, codes and texts are the ones the SDK test recordings show
 * (java {@code SynonymMapManagementTests}), where they show one.
 */
@QuarkusTest
@DisplayName("Azure AI Search: synonym maps")
class SearchSynonymMapsTest {

    private static final String SERVICE = "synonymsvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2025-09-01";
    private static final String ARM_API = "?api-version=2025-05-01";
    private static final String ARM_SERVICE = "/subscriptions/5ea4c400-0000-4000-8000-000000000003/resourceGroups/rg"
            + "/providers/Microsoft.Search/searchServices/" + SERVICE;
    private static final String ETAG_PATTERN = "\"0x[0-9A-F]+\"";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String map(String name, String synonyms) {
        return "{\"name\": \"" + name + "\", \"format\": \"solr\", \"synonyms\": \"" + synonyms + "\"}";
    }

    private static Response post(String body) {
        return given().contentType("application/json").body(body).when().post(BASE + "/synonymmaps" + API);
    }

    private static Response put(String name, String body) {
        return given().contentType("application/json").header("Prefer", "return=representation").body(body)
                .when().put(BASE + "/synonymmaps('" + name + "')" + API);
    }

    private static Response get(String name) {
        return given().when().get(BASE + "/synonymmaps('" + name + "')" + API);
    }

    @Test
    void creatingAMapAnswersItAsTheRecordingsShow() {
        post(map("amenities", "wifi, internet\\nhotel, motel => inn")).then().statusCode(201)
            .contentType(containsString("application/json"))
            .header("Location", endsWith(BASE + "/synonymmaps('amenities')" + API))
            .header("ETag", matchesPattern(ETAG_PATTERN))
            .body("keySet()", contains("@odata.context", "@odata.etag", "name", "format", "synonyms",
                    "encryptionKey"))
            .body("'@odata.context'", endsWith(BASE + "/$metadata#synonymmaps/$entity"))
            .body("'@odata.etag'", matchesPattern(ETAG_PATTERN))
            .body("name", equalTo("amenities"))
            .body("format", equalTo("solr"))
            .body("synonyms", equalTo("wifi, internet\nhotel, motel => inn"))
            .body("encryptionKey", nullValue());

        get("amenities").then().statusCode(200)
            .body("synonyms", equalTo("wifi, internet\nhotel, motel => inn"));
        // POST does not replace a map.
        post(map("amenities", "a, b")).then().statusCode(400)
            .body("error.message", equalTo("Cannot create synonym map 'amenities' because it already exists."));
    }

    @Test
    void putCreatesThenUpdatesAndAnEtagConditionGuardsTheUpdate() {
        String created = put("words", map("words", "word1,word2")).then().statusCode(201)
            .header("Location", endsWith(BASE + "/synonymmaps('words')" + API))
            .extract().header("ETag");

        String updated = given().contentType("application/json").header("Prefer", "return=representation")
            .header("If-Match", created).body(map("words", "mutated1, mutated2"))
            .when().put(BASE + "/synonymmaps('words')" + API).then().statusCode(200)
            .body("synonyms", equalTo("mutated1, mutated2"))
            .header("ETag", not(equalTo(created)))
            .extract().header("ETag");

        // The ETag the client held is stale now.
        given().contentType("application/json").header("If-Match", created).body(map("words", "x, y"))
            .when().put(BASE + "/synonymmaps('words')" + API).then().statusCode(412)
            .body("error.code", equalTo(""))
            .body("error.message", equalTo("The precondition given in one of the request headers evaluated to"
                    + " false. No change was made to the resource from this request."));
        // If-None-Match: * creates only.
        given().contentType("application/json").header("If-None-Match", "*").body(map("words", "x, y"))
            .when().put(BASE + "/synonymmaps('words')" + API).then().statusCode(412);
        get("words").then().statusCode(200).header("ETag", equalTo(updated));

        // The name in the body must be the one in the URL; one left out is the URL's.
        put("words", map("other", "x, y")).then().statusCode(400);
        put("named", "{\"format\": \"solr\", \"synonyms\": \"x, y\"}").then().statusCode(201)
            .body("name", equalTo("named"));
    }

    @Test
    void theListIsByNameAndTakesSelect() {
        post(map("beta", "word1,word2")).then().statusCode(201);
        post(map("alpha", "word1,word2")).then().statusCode(201);

        given().when().get(BASE + "/synonymmaps" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE + "/$metadata#synonymmaps"))
            .body("value.name", contains("alpha", "beta"))
            .body("value[0].keySet()", contains("@odata.etag", "name", "format", "synonyms", "encryptionKey"));
        given().when().get(BASE + "/synonymmaps" + API + "&$select=name").then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE + "/$metadata#synonymmaps(name)"))
            .body("value[0].keySet()", contains("name"))
            .body("value.name", contains("alpha", "beta"));
    }

    @Test
    void aMissingMapIs404InTheWordsOfEachOperation() {
        get("nothere").then().statusCode(404)
            .body("error.code", equalTo(""))
            .body("error.message", equalTo("No synonym map with the name 'nothere' was found in service '"
                    + SERVICE + "'."));
        given().when().delete(BASE + "/synonymmaps('nothere')" + API).then().statusCode(404)
            .body("error.code", equalTo(""))
            .body("error.message", equalTo("No synonymMap with the name 'nothere' was found in a service named '"
                    + SERVICE + "'."));
        // If-Match cannot be met by a missing map.
        given().header("If-Match", "*").when().delete(BASE + "/synonymmaps('nothere')" + API).then()
            .statusCode(412);

        post(map("gone", "a, b")).then().statusCode(201);
        given().when().delete(BASE + "/synonymmaps('gone')" + API).then().statusCode(204);
        get("gone").then().statusCode(404);
        given().when().delete(BASE + "/synonymmaps('gone')" + API).then().statusCode(404);
    }

    @Test
    void aRuleWithTwoMappingsIsRefusedInAzuresWords() {
        post(map("broken", "a => b => c")).then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.message", equalTo("Syntax error in line 1: 'a => b => c'. Only one explicit mapping (=>)"
                    + " can be specified in a synonym rule."))
            .body("error.details[0].code", equalTo("InvalidSynonymMapSyntax"));
        // Lines count from one, comments and blank lines included.
        post(map("broken", "# rules\\n\\nok, fine\\nx => y => z")).then().statusCode(400)
            .body("error.message", containsString("line 4: 'x => y => z'"));
        // An escaped mapping is a term, not a second mapping.
        post(map("escaped", "a \\\\=> b => c")).then().statusCode(201);
    }

    @Test
    void aBlankTermIsRefusedButEmptyPartsAreSkippedAsSolrSkipsThem() {
        for (String rules : new String[] {"a, ,b", "a,  => b", "a => b, ,c"}) {
            post(map("blank", rules)).then().statusCode(400)
                .body("error.code", equalTo("InvalidRequestParameter"))
                .body("error.message", containsString("A synonym rule cannot have an empty term."));
        }
        for (String rules : new String[] {"a,,b", "=> b", "a =>", "a, b,", "   "}) {
            post(map("skipped", rules)).then().statusCode(201);
            given().when().delete(BASE + "/synonymmaps('skipped')" + API).then().statusCode(204);
        }
    }

    @Test
    void aMapNeedsAValidNameTheSolrFormatAndRules() {
        post(map("Upper", "a, b")).then().statusCode(400);
        post(map("x", "a, b")).then().statusCode(400);
        post("{\"name\": \"wordy\", \"format\": \"wordnet\", \"synonyms\": \"a, b\"}").then().statusCode(400);
        post("{\"name\": \"wordy\", \"synonyms\": \"a, b\"}").then().statusCode(400);
        post("{\"name\": \"wordy\", \"format\": \"solr\"}").then().statusCode(400);
        post("{\"name\": \"wordy\", \"format\": \"solr\", \"synonyms\": 3}").then().statusCode(400);
        post("{\"name\": 3, \"format\": \"solr\", \"synonyms\": \"a, b\"}").then().statusCode(400);
        post("not json").then().statusCode(400);
    }

    @Test
    void anEncryptionKeyComesBackAsItWasSent() {
        post("{\"name\": \"keyed\", \"format\": \"solr\", \"synonyms\": \"a, b\", \"encryptionKey\":"
                + " {\"keyVaultKeyName\": \"k\", \"keyVaultKeyVersion\": \"1\","
                + " \"keyVaultUri\": \"https://vault.vault.azure.net\"}}").then().statusCode(201)
            .body("encryptionKey.keyVaultKeyName", equalTo("k"));
    }

    @Test
    void theServiceCountsItsMapsAndTheyGoWithTheService() {
        given().contentType("application/json").body("{\"location\": \"westus\", \"sku\": {\"name\": \"basic\"}}")
            .when().put(ARM_SERVICE + ARM_API).then().statusCode(201);
        post(map("one", "a, b")).then().statusCode(201);
        post(map("two", "c, d")).then().statusCode(201);

        given().when().get(BASE + "/servicestats" + API).then().statusCode(200)
            .body("counters.synonymMaps.usage", equalTo(2))
            .body("counters.synonymMaps.quota", equalTo(3));

        given().when().delete(ARM_SERVICE + ARM_API).then().statusCode(200);
        get("one").then().statusCode(404);
    }

    @Test
    void aMapOfTheSameServiceNameInAnotherCloudIsSeparate() {
        post(map("shared", "a, b")).then().statusCode(201);
        String governmentHost = SERVICE + ".search.azure.us";
        given().header("Host", governmentHost).when().get("/synonymmaps('shared')" + API).then().statusCode(404);
    }

    @Test
    void aLoneCarriageReturnEndsALineAsSolrReadsIt() {
        // Read as one comment line, the second rule would reach Solr unchecked and fail every index naming it.
        post(map("crs", "# a comment\\ra => b => c")).then().statusCode(400)
            .body("error.message", containsString("Syntax error in line 2: 'a => b => c'."));
    }
}

