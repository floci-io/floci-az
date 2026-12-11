package io.floci.az.services.search;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Searches run by a real Solr sidecar: the one test class that pulls and starts it. Every test shares one container
 * and one index of seven documents; the filter, sort, facet and scoring function tests share a second index of four,
 * and the tests that change an index use one of their own.
 */
@QuarkusTest
@TestProfile(SearchSolrDockerTest.WithSolr.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Azure AI Search: queries run by the Solr sidecar (Docker required)")
class SearchSolrDockerTest {

    /** Turns on the engine the test profile otherwise keeps off. */
    public static class WithSolr implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("%test.floci-az.services.search.engine.enabled", "true");
        }
    }

    private static final String SERVICE = "solrsvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2025-09-01";
    private static final String DOCS = BASE + "/indexes('hotels')/docs";
    private static final String SEARCH = DOCS + "/search.post.search" + API;

    private static final String HOTELS = """
            {"name": "hotels", "fields": [
              {"name": "id", "type": "Edm.String", "key": true, "searchable": false},
              {"name": "title", "type": "Edm.String"},
              {"name": "description", "type": "Edm.String", "analyzer": "en.lucene"},
              {"name": "tags", "type": "Collection(Edm.String)"},
              {"name": "rating", "type": "Edm.Double"},
              {"name": "secret", "type": "Edm.String", "retrievable": false},
              {"name": "code", "type": "Edm.String", "searchable": false},
              {"name": "address", "type": "Edm.ComplexType", "fields": [
                {"name": "city", "type": "Edm.String"}]},
              {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                {"name": "kind", "type": "Edm.String"}]}],
             "scoringProfiles": [
              {"name": "titleFirst", "text": {"weights": {"title": 5}}},
              {"name": "tagsFirst", "text": {"weights": {"tags": 5}}}]}""";

    private static final String INVENTORY = """
            {"name": "inventory", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "name", "type": "Edm.String"},
              {"name": "category", "type": "Edm.String", "searchable": false, "normalizer": "lowercase"},
              {"name": "stars", "type": "Edm.Int32"},
              {"name": "rating", "type": "Edm.Double"},
              {"name": "opened", "type": "Edm.DateTimeOffset"},
              {"name": "parking", "type": "Edm.Boolean"},
              {"name": "location", "type": "Edm.GeographyPoint"},
              {"name": "tags", "type": "Collection(Edm.String)"},
              {"name": "scores", "type": "Collection(Edm.Int32)"},
              {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                {"name": "type", "type": "Edm.String"},
                {"name": "price", "type": "Edm.Double"},
                {"name": "beds", "type": "Collection(Edm.ComplexType)", "fields": [
                  {"name": "size", "type": "Edm.String"}]}]}],
             "scoringProfiles": [
              {"name": "rated", "functions": [{"type": "magnitude", "fieldName": "rating", "boost": 3,
                "magnitude": {"boostingRangeStart": 0, "boostingRangeEnd": 5}}]},
              {"name": "near", "functions": [{"type": "distance", "fieldName": "location", "boost": 5,
                "distance": {"referencePointParameter": "here", "boostingDistance": 100}}]},
              {"name": "tagged", "functions": [{"type": "tag", "fieldName": "tags", "boost": 4,
                "tag": {"tagsParameter": "wanted"}}]}]}""";

    private boolean loaded;
    private boolean inventoryLoaded;
    private boolean analysisLoaded;

    /** A filesystem check only: Quarkus is not listening yet when this runs. */
    @BeforeAll
    void needsDocker() {
        boolean docker = Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null;
        assumeTrue(docker, "Docker is not available: skipping the queries the Solr sidecar runs");
    }

    /** Loads the shared index once, before the first test. */
    @BeforeEach
    void loadTheHotelsOnce() {
        if (loaded) {
            return;
        }
        loaded = true;
        given().post("/_floci/state/reset").then().statusCode(200);
        createIndex(HOTELS);
        upload("hotels", """
                {"id": "1", "title": "Seaside hotel with wifi", "tags": ["pool", "wifi"], "rating": 4.0,
                 "secret": "hidden words", "code": "luxury", "address": {"city": "Helsinki"},
                 "description": "Guests are running on the beach", "rooms": [{"kind": "suite"}, {"kind": "double"}]},
                {"id": "2", "title": "Luxury hotel", "tags": ["luxury", "wifi", "spa"], "rating": 5.0},
                {"id": "3", "title": "Budget hostel", "tags": ["cheap"], "rating": 2.5,
                 "address": {"city": "Tampere"}},
                {"id": "4", "title": "Luxury resort and spa", "tags": ["luxury", "beach"], "rating": 4.5},
                {"id": "5", "title": "Quiet place", "tags": ["sunset"]},
                {"id": "6", "title": "Sunset inn", "tags": ["quiet"]},
                {"id": "7", "title": "Motel", "description": "A motel that runs a small cafe"}""");
    }

    /** Loads the second shared index once, before the first test that needs it. */
    private void inventory() {
        if (inventoryLoaded) {
            return;
        }
        inventoryLoaded = true;
        createIndex(INVENTORY);
        upload("inventory", """
                {"id": "a", "name": "Alpha inn", "category": "Budget", "stars": 3, "rating": 3.5,
                 "opened": "2020-03-15T10:00:00Z", "parking": true,
                 "location": {"type": "Point", "coordinates": [24.94, 60.17]}, "tags": ["wifi", "pool"],
                 "scores": [1, 9],
                 "rooms": [{"type": "Suite", "price": 300, "beds": [{"size": "king"}]},
                           {"type": "Single", "price": 80}]},
                {"id": "b", "name": "beta lodge", "category": "LUXURY", "stars": 5, "rating": 4.8,
                 "opened": "2021-07-01T00:00:00Z", "parking": false,
                 "location": {"type": "Point", "coordinates": [2.35, 48.85]}, "tags": ["spa"], "scores": [5],
                 "rooms": [{"type": "Suite", "price": 90, "beds": [{"size": "queen"}]}]},
                {"id": "c", "name": "Gamma hotel", "category": "luxury", "stars": 4,
                 "opened": "2021-07-20T00:00:00Z", "tags": ["wifi"], "rooms": []},
                {"id": "d", "name": "delta", "stars": 1, "rating": 1.0, "parking": true, "tags": []}""");
    }

    private List<String> filtered(String filter) {
        inventory();
        return search("inventory", "{\"filter\": \"" + filter.replace("\"", "\\\"") + "\", \"select\": \"id\"}")
            .then().statusCode(200).extract().jsonPath().getList("value.id", String.class);
    }

    private Response inventorySearch(String body) {
        inventory();
        return search("inventory", body);
    }

    private static void createIndex(String definition) {
        given().contentType("application/json").body(definition).when().post(BASE + "/indexes" + API)
            .then().statusCode(201);
    }

    private static void upload(String index, String documents) {
        given().contentType("application/json").body("{\"value\": [" + documents + "]}")
            .when().post(BASE + "/indexes('" + index + "')/docs/search.index" + API).then().statusCode(200);
    }

    private static Response search(String body) {
        return search("hotels", body);
    }

    private static Response search(String index, String body) {
        return given().contentType("application/json").body(body)
            .when().post(BASE + "/indexes('" + index + "')/docs/search.post.search" + API);
    }

    @Test
    void aSearchAnswersTheMatchingDocumentsBestFirstWithTheirScores() {
        JsonPath answer = search("{\"search\": \"luxury\"}").then().statusCode(200)
            .contentType("application/json; odata.metadata=minimal; odata.streaming=true; charset=utf-8")
            .body("'@odata.context'", endsWith(BASE + "/indexes('hotels')/$metadata#docs(*)"))
            .body("value.id", containsInAnyOrder("2", "4"))
            .body("value[0].keySet()", contains("@search.score", "id", "title", "description", "tags", "rating",
                    "code", "address", "rooms"))
            .body("$", not(hasKey("@odata.count")))
            .body("$", not(hasKey("@search.nextPageParameters")))
            .extract().jsonPath();
        List<Float> scores = answer.getList("value.'@search.score'", Float.class);
        assertThat(scores.get(0), greaterThanOrEqualTo(scores.get(1)));
        assertThat(scores.get(1), greaterThan(0f));
    }

    @Test
    void aStarMatchesEveryDocumentWithTheScoreOneAndCountsThem() {
        search("{\"search\": \"*\", \"count\": true}").then().statusCode(200)
            .body("'@odata.count'", equalTo(7))
            .body("value", hasSize(7))
            .body("value.'@search.score'", everyItem(equalTo(1.0f)));
        search("{}").then().statusCode(200).body("value", hasSize(7));
    }

    @Test
    void theGetFormSearchesAsThePostFormDoes() {
        given().when().get(DOCS + API + "&search=luxury&$count=true&$select=id,rating").then().statusCode(200)
            .body("'@odata.count'", equalTo(2))
            .body("value.id", containsInAnyOrder("2", "4"))
            .body("value[0].keySet()", contains("@search.score", "id", "rating"));
    }

    @Test
    void searchModeAllNeedsEveryTermAndAnyTakesANegationAsOr() {
        search("{\"search\": \"luxury pool\", \"searchMode\": \"all\"}").then().statusCode(200)
            .body("value", hasSize(0));
        search("{\"search\": \"hotel wifi\", \"searchMode\": \"all\"}").then().statusCode(200)
            .body("value.id", containsInAnyOrder("1", "2"));
        // Azure's any: wifi OR NOT luxury, so every document without luxury matches too, with the score 1.
        search("{\"search\": \"wifi -luxury\"}").then().statusCode(200)
            .body("value.id", containsInAnyOrder("1", "2", "3", "5", "6", "7"));
        search("{\"search\": \"wifi -luxury\", \"searchMode\": \"all\"}").then().statusCode(200)
            .body("value.id", contains("1"));
    }

    @Test
    void phrasesAndPrefixesMatchAndTheFullSyntaxOperatorsAreNotSimpleOnes() {
        search("{\"search\": \"\\\"luxury hotel\\\"\"}").then().statusCode(200).body("value.id", contains("2"));
        search("{\"search\": \"hos*\"}").then().statusCode(200).body("value.id", contains("3"));
        // Fuzzy matching belongs to the full syntax: in the simple one "luxary~1" is a plain term.
        search("{\"search\": \"luxary~1\"}").then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void onlySearchableFieldsAreSearchedAndSearchFieldsNarrowsThem() {
        // "luxury" is also 1's code, which is not searchable; 1's secret is searchable but not retrievable.
        search("{\"search\": \"hidden\"}").then().statusCode(200).body("value.id", contains("1"))
            .body("value[0]", not(hasKey("secret")));
        search("{\"search\": \"spa\", \"searchFields\": \"title\"}").then().statusCode(200)
            .body("value.id", contains("4"));
        search("{\"search\": \"helsinki\", \"searchFields\": \"address/city\"}").then().statusCode(200)
            .body("value.id", contains("1"));
        search("{\"search\": \"suite\", \"searchFields\": \"rooms/kind\"}").then().statusCode(200)
            .body("value.id", contains("1"))
            .body("value[0].rooms.kind", contains("suite", "double"));
    }

    @Test
    void aLanguageAnalyzerStemsAsLucenesDoes() {
        search("{\"search\": \"run\", \"searchFields\": \"description\"}").then().statusCode(200)
            .body("value.id", containsInAnyOrder("1", "7"));
        search("{\"search\": \"run\", \"searchFields\": \"title\"}").then().statusCode(200)
            .body("value", hasSize(0));
    }

    @Test
    void theFullSyntaxTakesFieldsFuzzinessRegularExpressionsAndBooleans() {
        search("{\"search\": \"title:luxury\", \"queryType\": \"full\"}").then().statusCode(200)
            .body("value.id", containsInAnyOrder("2", "4"));
        search("{\"search\": \"address/city:tampere\", \"queryType\": \"full\"}").then().statusCode(200)
            .body("value.id", contains("3"));
        search("{\"search\": \"luxary~1\", \"queryType\": \"full\"}").then().statusCode(200)
            .body("value.id", containsInAnyOrder("2", "4"));
        search("{\"search\": \"/hos.*/\", \"queryType\": \"full\"}").then().statusCode(200)
            .body("value.id", contains("3"));
        search("{\"search\": \"luxury AND NOT spa\", \"queryType\": \"full\", \"searchFields\": \"title\"}")
            .then().statusCode(200).body("value.id", contains("2"));
        search("{\"search\": \"\\\"seaside wifi\\\"~3\", \"queryType\": \"full\"}").then().statusCode(200)
            .body("value.id", contains("1"));
    }

    @Test
    void highlightsMarkTheMatchesOfTheNamedFields() {
        search("{\"search\": \"luxury\", \"highlight\": \"title,tags\", \"select\": \"id\"}").then()
            .statusCode(200)
            .body("value.find { it.id == '2' }.'@search.highlights'.title", contains("<em>Luxury</em> hotel"))
            .body("value.find { it.id == '2' }.'@search.highlights'.tags", contains("<em>luxury</em>"));
        search("{\"search\": \"helsinki\", \"highlight\": \"address/city\", \"highlightPreTag\": \"[\","
                + " \"highlightPostTag\": \"]\"}").then().statusCode(200)
            .body("value[0].'@search.highlights'.'address/city'", contains("[Helsinki]"));
        search("{\"search\": \"luxury\"}").then().statusCode(200)
            .body("value[0]", not(hasKey("@search.highlights")));
        search("{\"search\": \"luxury\", \"highlight\": \"title-1\", \"select\": \"id\"}").then()
            .statusCode(200)
            .body("value.find { it.id == '2' }.'@search.highlights'.title", contains("<em>Luxury</em> hotel"));
    }

    @Test
    void aScoringProfileWeighsItsFields() {
        search("{\"search\": \"sunset quiet\", \"scoringProfile\": \"titleFirst\"}").then().statusCode(200)
            .body("value.id", contains("6", "5"));
        search("{\"search\": \"sunset\", \"scoringProfile\": \"tagsFirst\"}").then().statusCode(200)
            .body("value.id", contains("5", "6"));
    }

    @Test
    void selectAndTopAndSkipShapeTheResults() {
        search("{\"search\": \"luxury hotel\", \"select\": \"id\", \"top\": 1, \"skip\": 1, \"count\": true}")
            .then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].keySet()", contains("@search.score", "id"))
            .body("'@odata.count'", equalTo(3))
            // The page holds all the top asked for, so there is no next page, though more documents match.
            .body("$", not(hasKey("@search.nextPageParameters")));
        search("{\"search\": \"*\", \"top\": 0, \"count\": true}").then().statusCode(200)
            .body("value", hasSize(0)).body("'@odata.count'", equalTo(7));
        search("{\"search\": \"*\", \"skip\": 10}").then().statusCode(200).body("value", hasSize(0));
        search("{\"search\": \"luxury\", \"sessionId\": \"s\", \"scoringStatistics\": \"global\","
                + " \"minimumCoverage\": 80, \"facets\": [], \"answers\": \"none\", \"aNewerProperty\": true}")
            .then().statusCode(200)
            .body("value", hasSize(2))
            .body("'@search.coverage'", equalTo(100.0f));
    }

    @Test
    void withoutTopAPageHoldsFiftyAndTheAnswerSaysWhereTheNextStarts() {
        createIndex("""
                {"name": "paged", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String"}]}""");
        upload("paged", IntStream.range(10, 70).mapToObj(i -> "{\"id\": \"p" + i + "\", \"title\": \"paged\"}")
                .collect(Collectors.joining(",")));
        JsonPath first = search("paged", "{\"search\": \"paged\", \"count\": true}").then().statusCode(200)
            .body("value", hasSize(50))
            .body("'@odata.count'", equalTo(60))
            .body("'@search.nextPageParameters'.search", equalTo("paged"))
            .body("'@search.nextPageParameters'.skip", equalTo(50))
            .body("'@search.nextPageParameters'", not(hasKey("top")))
            .body("'@odata.nextLink'", endsWith("/indexes('paged')/docs/search.post.search?api-version=2025-09-01"))
            .extract().jsonPath();
        Map<String, Object> next = first.getMap("'@search.nextPageParameters'");
        given().contentType("application/json").body(next)
            .when().post(BASE + "/indexes('paged')/docs/search.post.search" + API).then().statusCode(200)
            .body("value", hasSize(10))
            .body("$", not(hasKey("@odata.nextLink")));
        given().when().get(BASE + "/indexes('paged')/docs" + API + "&search=paged").then().statusCode(200)
            .body("value", hasSize(50))
            .body("'@odata.nextLink'", containsString("search=paged"))
            .body("'@odata.nextLink'", endsWith("$skip=50"));
    }

    @Test
    void aSearchSeesTheDocumentsAndTheIndexAsTheLastWriteLeftThem() {
        createIndex("""
                {"name": "changing", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String"}]}""");
        upload("changing", "{\"id\": \"a\", \"title\": \"first words\"}, {\"id\": \"b\", \"title\": \"first too\"}");
        search("changing", "{\"search\": \"first\"}").then().statusCode(200).body("value.id",
                containsInAnyOrder("a", "b"));

        upload("changing", "{\"@search.action\": \"delete\", \"id\": \"a\"},"
                + " {\"@search.action\": \"merge\", \"id\": \"b\", \"title\": \"second words\"}");
        search("changing", "{\"search\": \"first\"}").then().statusCode(200).body("value", hasSize(0));
        search("changing", "{\"search\": \"second\"}").then().statusCode(200).body("value.id", contains("b"));

        // A field the update adds is searchable at once: the collection is built again from storage.
        given().contentType("application/json").body("""
                {"name": "changing", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String"},
                  {"name": "note", "type": "Edm.String"}]}""")
            .when().put(BASE + "/indexes('changing')" + API).then().statusCode(200);
        upload("changing", "{\"@search.action\": \"merge\", \"id\": \"b\", \"note\": \"remark\"}");
        search("changing", "{\"search\": \"remark\"}").then().statusCode(200).body("value.id", contains("b"));

        // An index deleted and created again starts empty.
        given().when().delete(BASE + "/indexes('changing')" + API).then().statusCode(204);
        createIndex("""
                {"name": "changing", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String"}]}""");
        search("changing", "{\"search\": \"*\", \"count\": true}").then().statusCode(200)
            .body("'@odata.count'", equalTo(0));
    }

    @Test
    void aSingleDocumentScoresAsLucenesBm25() {
        createIndex("""
                {"name": "single", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String"}]}""");
        upload("single", "{\"id\": \"a\", \"title\": \"alone\"}");
        // idf = ln(1 + (1 - 1 + 0.5) / (1 + 0.5)); tf part = 1 / (1 + 1.2 * (1 - 0.75 + 0.75 * 1)).
        double expected = Math.log(1 + 0.5 / 1.5) / (1 + 1.2);
        float score = search("single", "{\"search\": \"alone\"}").then().statusCode(200)
            .extract().path("value[0].'@search.score'");
        assertThat((double) score, closeTo(expected, 1e-6));
    }

    // ── Filters, sorting, facets and scoring functions ───────────────────────

    @Test
    void aFilterComparesNumbersDatesStringsAndBooleansAndKeepsNullApart() {
        assertThat(filtered("stars ge 4"), containsInAnyOrder("b", "c"));
        assertThat(filtered("stars gt 3.5"), containsInAnyOrder("b", "c"));
        assertThat(filtered("5 le stars"), contains("b"));
        assertThat(filtered("rating lt 4 and parking"), containsInAnyOrder("a", "d"));
        assertThat(filtered("not (stars gt 3) or rating eq null"), containsInAnyOrder("a", "c", "d"));
        // ne is true for a document without a value, as Learn's table has it.
        assertThat(filtered("rating ne 4.8"), containsInAnyOrder("a", "c", "d"));
        assertThat(filtered("opened ge 2021-01-01T00:00:00Z"), containsInAnyOrder("b", "c"));
        assertThat(filtered("opened lt 2021-07-10T00:00:00+02:00"), containsInAnyOrder("a", "b"));
        assertThat(filtered("name eq 'beta lodge'"), contains("b"));
        assertThat(filtered("name eq 'Beta lodge'"), hasSize(0));
        // The lowercase normalizer applies to the values and to the constant.
        assertThat(filtered("category eq 'LUXURY'"), containsInAnyOrder("b", "c"));
        assertThat(filtered("search.in(category, 'budget|Luxury', '|')"), containsInAnyOrder("a", "b", "c"));
        assertThat(filtered("parking eq false"), contains("b"));
    }

    @Test
    void aLambdaTestsOneElementOfACollectionAtATime() {
        assertThat(filtered("tags/any(t: t eq 'wifi')"), containsInAnyOrder("a", "c"));
        assertThat(filtered("tags/any()"), containsInAnyOrder("a", "b", "c"));
        assertThat(filtered("not tags/any()"), contains("d"));
        assertThat(filtered("tags/all(t: t ne 'wifi')"), containsInAnyOrder("b", "d"));
        // a's scores are 1 and 9: neither is between 2 and 8.
        assertThat(filtered("scores/any(s: s gt 2 and s lt 8)"), contains("b"));
        // a has a suite and a room under 100, but not one room that is both.
        assertThat(filtered("rooms/any(r: r/type eq 'Suite' and r/price lt 100)"), contains("b"));
        assertThat(filtered("rooms/all(r: r/price gt 85)"), containsInAnyOrder("b", "c", "d"));
        assertThat(filtered("rooms/any(r: r/beds/any(b: b/size eq 'king'))"), contains("a"));
        // A child document is never a result of its own.
        inventorySearch("{\"search\": \"*\", \"count\": true}").then().statusCode(200)
            .body("'@odata.count'", equalTo(4));
    }

    @Test
    void geoDistanceFiltersAndSortsInKilometres() {
        assertThat(filtered("geo.distance(location, geography'POINT(24.9 60.2)') lt 10"), contains("a"));
        assertThat(filtered("geo.distance(location, geography'POINT(24.9 60.2)') gt 10"), contains("b"));
        assertThat(filtered("geo.distance(location, geography'POINT(24.9 60.2)') lt 0"), hasSize(0));
        assertThat(filtered("geo.distance(location, geography'POINT(24.9 60.2)') ge 0"),
                containsInAnyOrder("a", "b"));
        List<String> nearest = inventorySearch("{\"orderby\": \"geo.distance(location,"
                + " geography'POINT(2.3 48.8)')\", \"select\": \"id\"}").then().statusCode(200)
            .extract().jsonPath().getList("value.id", String.class);
        assertThat(nearest.subList(0, 2), contains("b", "a"));
    }

    @Test
    void searchIsMatchFiltersByTextAndIsMatchScoringAlsoScores() {
        assertThat(filtered("search.ismatch('lodge', 'name')"), contains("b"));
        JsonPath answer = inventorySearch("{\"filter\": \"search.ismatchscoring('lodge') or stars eq 1\","
                + " \"select\": \"id\"}").then().statusCode(200).extract().jsonPath();
        assertThat(answer.getList("value.id", String.class), contains("b", "d"));
        assertThat(answer.getFloat("value[0].'@search.score'"), greaterThan(0f));
        assertThat(answer.getFloat("value[1].'@search.score'"), equalTo(0f));
    }

    @Test
    void orderByPutsNullsFirstAscendingAndLastDescending() {
        assertThat(ordered("rating desc"), contains("b", "a", "d", "c"));
        assertThat(ordered("rating"), contains("c", "d", "a", "b"));
        // Ordinal: upper case before lower case.
        assertThat(ordered("name asc"), contains("a", "c", "b", "d"));
        assertThat(ordered("category asc, stars desc"), contains("d", "a", "b", "c"));
        assertThat(ordered("parking desc, stars"), contains("d", "a", "b", "c"));
    }

    private List<String> ordered(String orderBy) {
        return inventorySearch("{\"orderby\": \"" + orderBy + "\", \"select\": \"id\"}").then().statusCode(200)
            .extract().jsonPath().getList("value.id", String.class);
    }

    @Test
    void facetsCountTheDocumentsByValueRangeAndInterval() {
        JsonPath facets = inventorySearch("{\"top\": 0, \"facets\": [\"category\", \"tags,sort:value\","
                + " \"stars,values:2|4\", \"rating,interval:2\", \"opened,interval:month\", \"rooms/type\","
                + " \"parking\"]}").then().statusCode(200)
            .body("value", hasSize(0))
            .extract().jsonPath();
        assertThat(facets.getList("'@search.facets'.category.value"), contains("luxury", "budget"));
        assertThat(facets.getList("'@search.facets'.category.count"), contains(2, 1));
        assertThat(facets.getList("'@search.facets'.tags.value"), contains("pool", "spa", "wifi"));
        assertThat(facets.getList("'@search.facets'.stars"), contains(Map.of("to", 2, "count", 1),
                Map.of("from", 2, "to", 4, "count", 1), Map.of("from", 4, "count", 2)));
        assertThat(facets.getList("'@search.facets'.rating.value"), contains(0, 2, 4));
        assertThat(facets.getList("'@search.facets'.opened.value"), contains("2020-03-01T00:00:00Z",
                "2021-07-01T00:00:00Z"));
        assertThat(facets.getList("'@search.facets'.opened.count"), contains(1, 2));
        // Range bounds as recorded from Azure (net RangeFacets): dates with milliseconds, a double field's as doubles.
        String ranges = inventorySearch("{\"top\": 0, \"facets\": [\"opened,values:2021-01-01T00:00:00Z\","
                + " \"rating,values:2|4\"]}").then().statusCode(200).extract().asString();
        assertThat(ranges, containsString("\"to\":\"2021-01-01T00:00:00.000Z\""));
        assertThat(ranges, containsString("\"from\":2.0,\"to\":4.0"));
        // Counted per document: a has two rooms but one suite.
        assertThat(facets.getList("'@search.facets'.'rooms/type'.value"), contains("Suite", "Single"));
        assertThat(facets.getList("'@search.facets'.'rooms/type'.count"), contains(2, 1));
        assertThat(facets.getList("'@search.facets'.parking.value"), contains(true, false));

        inventorySearch("{\"filter\": \"stars ge 4\", \"facets\": [\"category\"]}").then().statusCode(200)
            .body("'@search.facets'.category.value", contains("luxury"));
        inventorySearch("{\"search\": \"*\"}").then().statusCode(200).body("$", not(hasKey("@search.facets")));
    }

    @Test
    void aNaNIsAValueButComparesWithNothingAndALargeBucketKeepsItsSize() {
        createIndex("""
                {"name": "special", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "rating", "type": "Edm.Double"},
                  {"name": "prices", "type": "Collection(Edm.Double)"},
                  {"name": "serial", "type": "Edm.Int64"}]}""");
        upload("special", """
                {"id": "nan", "rating": "NaN", "prices": ["NaN"]},
                {"id": "one", "rating": 1.0, "prices": [1.0]},
                {"id": "none"},
                {"id": "big", "rating": 1e20, "serial": 9223372036854775806}""");
        assertThat(ids("special", "rating eq null"), contains("none"));
        assertThat(ids("special", "rating ne null"), containsInAnyOrder("nan", "one", "big"));
        assertThat(ids("special", "rating gt 0"), containsInAnyOrder("one", "big"));
        assertThat(ids("special", "prices/any()"), containsInAnyOrder("nan", "one"));
        assertThat(ids("special", "prices/any(p: p ne 1)"), contains("nan"));
        assertThat(ids("special", "prices/all(p: p ge 1)"), containsInAnyOrder("one", "none", "big"));

        // A whole-number start past a long stays a double rather than wrapping. (A width of 1 at 1e20 is below a
        // double's resolution, so the width is one a double can step by.)
        search("special", "{\"top\": 0, \"facets\": [\"rating,interval:10000000000000000000\"]}").then()
            .statusCode(200)
            .body(containsString("\"value\":1.0E20"));
        // 1 to 1e20 by 1 is far past the bucket limit, so the buckets come from the distinct values; the 1e20 one
        // is empty at a double's resolution and left out.
        search("special", "{\"top\": 0, \"facets\": [\"rating,interval:1\"]}").then().statusCode(200)
            .body("'@search.facets'.rating.value", contains(1))
            .body("'@search.facets'.rating.count", contains(1));
        // A boundary of a long field keeps every digit, though it has 19.
        search("special", "{\"top\": 0, \"facets\": [\"serial,values:9223372036854775806\"]}").then()
            .statusCode(200)
            .body(containsString("{\"to\":9223372036854775806,\"count\":0}"))
            .body(containsString("{\"from\":9223372036854775806,\"count\":1}"));
    }

    private static List<String> ids(String index, String filter) {
        return search(index, "{\"filter\": \"" + filter + "\", \"select\": \"id\"}").then().statusCode(200)
            .extract().jsonPath().getList("value.id", String.class);
    }

    @Test
    void scoringFunctionsBoostByMagnitudeDistanceAndTags() {
        assertThat(boosted("{\"scoringProfile\": \"rated\"}"), contains("b", "a", "d", "c"));
        assertThat(boosted("{\"scoringProfile\": \"near\", \"scoringParameters\": [\"here-24.9,60.2\"]}")
                .getFirst(), equalTo("a"));
        assertThat(boosted("{\"scoringProfile\": \"tagged\", \"scoringParameters\": [\"wanted-spa\"]}")
                .getFirst(), equalTo("b"));
    }

    private List<String> boosted(String body) {
        return inventorySearch(body).then().statusCode(200).extract().jsonPath().getList("value.id", String.class);
    }

    // ── Synonyms, custom analyzers and analysis (Phase 5a) ───────────────────

    private static Response analyze(String index, String body) {
        return given().contentType("application/json").body(body)
            .when().post(BASE + "/indexes('" + index + "')/search.analyze" + API);
    }

    private static void synonymMap(String name, String rules) {
        given().contentType("application/json").header("Prefer", "return=representation")
            .body("{\"name\": \"" + name + "\", \"format\": \"solr\", \"synonyms\": \"" + rules + "\"}")
            .when().put(BASE + "/synonymmaps('" + name + "')" + API).then().statusCode(anyOf(equalTo(200), equalTo(201)));
    }

    private static List<String> found(String index, String body) {
        return search(index, body).then().statusCode(200).extract().jsonPath().getList("value.id", String.class);
    }

    @Test
    void aSynonymMapExpandsTheQueriesOfTheFieldsThatNameItAndItsUpdatesApply() {
        synonymMap("amenities", "wifi, internet\\nmotel => inn");
        createIndex("""
                {"name": "synonyms", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String", "synonymMaps": ["amenities"]},
                  {"name": "plain", "type": "Edm.String"},
                  {"name": "story", "type": "Edm.String", "analyzer": "en.lucene", "synonymMaps": ["amenities"]},
                  {"name": "missing", "type": "Edm.String", "synonymMaps": ["nosuchmap"]}]}""");
        upload("synonyms", """
                {"id": "1", "title": "Free wifi", "plain": "free wifi", "story": "Guests running to the beach"},
                {"id": "2", "title": "The old inn", "plain": "the old inn"},
                {"id": "3", "title": "Roadside motel", "plain": "roadside motel", "missing": "motel"}""");

        // Equivalent terms find each other, on the fields that name the map only.
        assertThat(found("synonyms", "{\"search\": \"internet\", \"searchFields\": \"title\"}"), contains("1"));
        assertThat(found("synonyms", "{\"search\": \"internet\", \"searchFields\": \"plain\"}"), hasSize(0));
        // An explicit mapping rewrites the query: motel finds inn, and no longer motel itself.
        assertThat(found("synonyms", "{\"search\": \"motel\", \"searchFields\": \"title\"}"), contains("2"));
        // Learn: a query that includes a field whose map is gone fails with a 404, here a map never created too,
        // and so does one over all the searchable fields; a filter alone, or a search of other fields, still runs.
        search("synonyms", "{\"search\": \"motel\", \"searchFields\": \"missing\"}").then().statusCode(404)
            .body("error.message", containsString("'nosuchmap'"));
        search("synonyms", "{\"search\": \"motel\"}").then().statusCode(404);
        assertThat(found("synonyms", "{\"search\": \"*\", \"filter\": \"id eq '3'\"}"), contains("3"));

        // A language analyzer keeps stemming its field with synonyms written into it.
        synonymMap("amenities", "wifi, internet\\nmotel => inn\\nbeach, seaside");
        assertThat(found("synonyms", "{\"search\": \"seaside\", \"searchFields\": \"story\"}"), contains("1"));
        assertThat(found("synonyms", "{\"search\": \"run\", \"searchFields\": \"story\"}"), contains("1"));
        // The update reloaded the collection without reindexing: the new rule applies to the other field too.
        assertThat(found("synonyms", "{\"search\": \"seaside\", \"searchFields\": \"title\"}"), hasSize(0));
        upload("synonyms", "{\"id\": \"4\", \"title\": \"Beach house\"}");
        assertThat(found("synonyms", "{\"search\": \"seaside\", \"searchFields\": \"title\"}"), contains("4"));

        // Deleting the map fails the searches of its fields until it is back.
        given().when().delete(BASE + "/synonymmaps('amenities')" + API).then().statusCode(204);
        search("synonyms", "{\"search\": \"internet\", \"searchFields\": \"title\"}").then().statusCode(404);
        assertThat(found("synonyms", "{\"search\": \"inn\", \"searchFields\": \"plain\"}"), contains("2"));
        synonymMap("amenities", "wifi, internet");
        assertThat(found("synonyms", "{\"search\": \"internet\", \"searchFields\": \"title\"}"), contains("1"));
    }

    @Test
    void synonymRulesPassThroughTheCharFiltersOfTheFieldsAnalyzer() {
        // Learn: synonyms are subject to the same text analysis as the field. Its char filter makes e-mail one token,
        // e_mail; so must the rule, or it would name tokens the field never has.
        synonymMap("hyphenated", "e-mail, post");
        createIndex("""
                {"name": "hyphens", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "body", "type": "Edm.String", "analyzer": "joined", "synonymMaps": ["hyphenated"]},
                  {"name": "split", "type": "Edm.String", "analyzer": "split", "synonymMaps": ["hyphenated"]}],
                 "analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "joined",
                   "tokenizer": "standard_v2", "tokenFilters": ["lowercase"], "charFilters": ["dashes"]},
                  {"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "split",
                   "tokenizer": "on_dashes", "tokenFilters": ["lowercase"]}],
                 "tokenizers": [{"@odata.type": "#Microsoft.Azure.Search.PatternTokenizer", "name": "on_dashes",
                   "pattern": "[-\\\\s]+"}],
                 "charFilters": [{"@odata.type": "#Microsoft.Azure.Search.MappingCharFilter", "name": "dashes",
                   "mappings": ["-=>_"]}]}""");
        upload("hyphens", "{\"id\": \"1\", \"body\": \"Send an e-mail\"},"
                + "{\"id\": \"2\", \"split\": \"Send an e-mail\"}");
        assertThat(found("hyphens", "{\"search\": \"post\", \"searchFields\": \"body\"}"), contains("1"));
        // A pattern tokenizer splits the rule's e-mail as it splits the text, into e and mail.
        assertThat(found("hyphens", "{\"search\": \"post\", \"searchFields\": \"split\"}"), contains("2"));
    }

    @Test
    void aSynonymTermTheTokenizerDropsLeavesTheIndexSearchable() {
        // Solr refuses a rules file whose term analyzes to no token; floci-az leaves such a term out.
        synonymMap("symbols", "and, &\\nplus, +, extra\\n123, onetwothree");
        // The simple analyzer's letter tokenizer also breaks digits alone into no token.
        createIndex("""
                {"name": "symbols", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "title", "type": "Edm.String", "synonymMaps": ["symbols"]},
                  {"name": "letters", "type": "Edm.String", "analyzer": "simple", "synonymMaps": ["symbols"]}]}""");
        upload("symbols", "{\"id\": \"1\", \"title\": \"Bed plus breakfast\", \"letters\": \"Bed plus\"}");
        assertThat(found("symbols", "{\"search\": \"extra\", \"searchFields\": \"title\"}"), contains("1"));
        assertThat(found("symbols", "{\"search\": \"extra\", \"searchFields\": \"letters\"}"), contains("1"));
    }

    @Test
    void aCustomAnalyzerSearchesAsTheRecordingShows() {
        // java CustomAnalyzerTests.canSearchWithCustomAnalyzer.
        createIndex("""
                {"name": "emails", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "message", "type": "Edm.String", "searchable": true, "analyzer": "my_email_analyzer"}],
                 "analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "my_email_analyzer",
                   "tokenizer": "standard_v2", "charFilters": ["my_email_filter"]}],
                 "charFilters": [{"@odata.type": "#Microsoft.Azure.Search.PatternReplaceCharFilter",
                   "name": "my_email_filter", "pattern": "@", "replacement": "_"}]}""");
        upload("emails", """
                {"id": "1", "message": "My email is someone@somewhere.something."},
                {"id": "2", "message": "His email is someone@nowhere.nothing."}""");
        assertThat(found("emails", "{\"search\": \"someone@somewhere.something\"}"), contains("1"));
    }

    /** Every kind of custom component, each in an analyzer of its own that a field uses, so Solr builds each. */
    private static final List<String> TOKENIZERS = List.of(
            "{\"@odata.type\": \"#Microsoft.Azure.Search.ClassicTokenizer\", \"maxTokenLength\": 100}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.EdgeNGramTokenizer\", \"minGram\": 1, \"maxGram\": 3,"
                    + " \"tokenChars\": [\"letter\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.KeywordTokenizer\", \"bufferSize\": 100}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.KeywordTokenizerV2\", \"maxTokenLength\": 100}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.MicrosoftLanguageTokenizer\", \"language\": \"english\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.MicrosoftLanguageStemmingTokenizer\","
                    + " \"language\": \"french\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.NGramTokenizer\", \"minGram\": 2, \"maxGram\": 3}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PathHierarchyTokenizerV2\", \"delimiter\": \"/\","
                    + " \"replacement\": \"-\", \"reverse\": true, \"skip\": 1}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternTokenizer\", \"pattern\": \"\\\\s+\","
                    + " \"flags\": \"CASE_INSENSITIVE|COMMENTS\", \"group\": -1}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StandardTokenizer\", \"maxTokenLength\": 100}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StandardTokenizerV2\", \"maxTokenLength\": 100}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.UaxUrlEmailTokenizer\", \"maxTokenLength\": 100}");

    private static final List<String> TOKEN_FILTERS = List.of(
            "{\"@odata.type\": \"#Microsoft.Azure.Search.AsciiFoldingTokenFilter\", \"preserveOriginal\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.CjkBigramTokenFilter\", \"ignoreScripts\": [\"han\"],"
                    + " \"outputUnigrams\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.CommonGramTokenFilter\", \"commonWords\": [\"the\"],"
                    + " \"ignoreCase\": true, \"queryMode\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.DictionaryDecompounderTokenFilter\","
                    + " \"wordList\": [\"dog\", \"house\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.EdgeNGramTokenFilterV2\", \"minGram\": 1,"
                    + " \"maxGram\": 3, \"side\": \"back\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.ElisionTokenFilter\", \"articles\": [\"l\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.KeepTokenFilter\", \"keepWords\": [\"keep\"],"
                    + " \"keepWordsCase\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.KeywordMarkerTokenFilter\", \"keywords\": [\"run\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.LengthTokenFilter\", \"min\": 1, \"max\": 50}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.LimitTokenFilter\", \"maxTokenCount\": 100,"
                    + " \"consumeAllTokens\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.NGramTokenFilterV2\", \"minGram\": 2, \"maxGram\": 3}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternCaptureTokenFilter\","
                    + " \"patterns\": [\"(\\\\d+)\", \"([a-z]+)\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternReplaceTokenFilter\", \"pattern\": \"a\","
                    + " \"replacement\": \"b\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PhoneticTokenFilter\", \"encoder\": \"doubleMetaphone\","
                    + " \"replace\": false}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PhoneticTokenFilter\", \"encoder\": \"beiderMorse\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.PhoneticTokenFilter\", \"encoder\": \"caverphone1\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.ShingleTokenFilter\", \"maxShingleSize\": 3,"
                    + " \"outputUnigramsIfNoShingles\": true, \"tokenSeparator\": \"_\", \"filterToken\": \"x\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.SnowballTokenFilter\", \"language\": \"lovins\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StemmerTokenFilter\", \"language\": \"lightNynorsk\"}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StemmerOverrideTokenFilter\","
                    + " \"rules\": [\"running, runs => run\"]}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StopwordsTokenFilter\", \"stopwordsList\": \"french\","
                    + " \"removeTrailing\": false}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.StopwordsTokenFilter\", \"stopwords\": [\"foo\"],"
                    + " \"ignoreCase\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.SynonymTokenFilter\","
                    + " \"synonyms\": [\"usa, united states\", \"car => auto\"], \"expand\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.TruncateTokenFilter\", \"length\": 10}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.UniqueTokenFilter\", \"onlyOnSamePosition\": true}",
            "{\"@odata.type\": \"#Microsoft.Azure.Search.WordDelimiterTokenFilter\", \"catenateAll\": true,"
                    + " \"protectedWords\": [\"wi-fi\"]}");

    private static final List<String> TOKEN_FILTER_NAMES = List.of("arabic_normalization", "apostrophe",
            "asciifolding", "cjk_bigram", "cjk_width", "classic", "common_grams", "edgeNGram_v2", "elision",
            "german_normalization", "hindi_normalization", "indic_normalization", "keyword_repeat", "kstem", "length",
            "limit", "lowercase", "nGram_v2", "persian_normalization", "phonetic", "porter_stem", "reverse",
            "scandinavian_normalization", "scandinavian_folding", "shingle", "snowball", "sorani_normalization",
            "stemmer", "stopwords", "trim", "truncate", "unique", "uppercase", "word_delimiter");

    private static final List<String> TOKENIZER_NAMES = List.of("classic", "edgeNGram", "keyword_v2", "letter",
            "lowercase", "microsoft_language_tokenizer", "microsoft_language_stemming_tokenizer", "nGram",
            "path_hierarchy_v2", "pattern", "standard_v2", "uax_url_email", "whitespace");

    private static String named(String component, String name) {
        return component.replaceFirst("\\{", "{\"name\": \"" + name + "\", ");
    }

    private void analysisIndex() {
        if (analysisLoaded) {
            return;
        }
        analysisLoaded = true;
        StringBuilder fields = new StringBuilder("{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}");
        List<String> analyzers = new ArrayList<>();
        for (int i = 0; i < TOKENIZERS.size(); i++) {
            analyzers.add("{\"@odata.type\": \"#Microsoft.Azure.Search.CustomAnalyzer\", \"name\": \"tok" + i
                    + "\", \"tokenizer\": \"t" + i + "\"}");
        }
        for (int i = 0; i < TOKEN_FILTERS.size(); i++) {
            analyzers.add("{\"@odata.type\": \"#Microsoft.Azure.Search.CustomAnalyzer\", \"name\": \"filter" + i
                    + "\", \"tokenizer\": \"whitespace\", \"tokenFilters\": [\"lowercase\", \"f" + i + "\"]}");
        }
        analyzers.add("""
                {"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "mapped", "tokenizer": "whitespace",
                 "charFilters": ["html_strip", "phonemes", "dashes"], "tokenFilters": ["lowercase"]}""");
        analyzers.add("""
                {"@odata.type": "#Microsoft.Azure.Search.PatternAnalyzer", "name": "pipes", "lowercase": false,
                 "pattern": "|", "flags": "LITERAL", "stopwords": ["and"]}""");
        analyzers.add("""
                {"@odata.type": "#Microsoft.Azure.Search.StandardAnalyzer", "name": "short", "maxTokenLength": 5,
                 "stopwords": ["the"]}""");
        analyzers.add("""
                {"@odata.type": "#Microsoft.Azure.Search.StopAnalyzer", "name": "stopx", "stopwords": ["x"]}""");
        int fieldCount = 0;
        for (String analyzer : analyzers) {
            String name = analyzer.replaceAll("(?s).*\"name\": \"([^\"]+)\".*", "$1");
            fields.append(", {\"name\": \"f_").append(fieldCount++).append("\", \"type\": \"Edm.String\",")
                .append(" \"analyzer\": \"").append(name).append("\"}");
        }
        List<String> tokenizers = new ArrayList<>();
        for (int i = 0; i < TOKENIZERS.size(); i++) {
            tokenizers.add(named(TOKENIZERS.get(i), "t" + i));
        }
        List<String> tokenFilters = new ArrayList<>();
        for (int i = 0; i < TOKEN_FILTERS.size(); i++) {
            tokenFilters.add(named(TOKEN_FILTERS.get(i), "f" + i));
        }
        createIndex("{\"name\": \"analysis\", \"fields\": [" + fields + "], \"analyzers\": ["
                + String.join(", ", analyzers) + "], \"tokenizers\": [" + String.join(", ", tokenizers)
                + "], \"tokenFilters\": [" + String.join(", ", tokenFilters) + "], \"charFilters\": ["
                + "{\"@odata.type\": \"#Microsoft.Azure.Search.MappingCharFilter\", \"name\": \"phonemes\","
                + " \"mappings\": [\"ph=>f\", \"qu=>k\"]},"
                + " {\"@odata.type\": \"#Microsoft.Azure.Search.PatternReplaceCharFilter\", \"name\": \"dashes\","
                + " \"pattern\": \"-+\", \"replacement\": \" \"}]}");
        StringBuilder document = new StringBuilder("{\"id\": \"1\"");
        for (int i = 0; i < fieldCount; i++) {
            document.append(", \"f_").append(i).append("\": \"The quick-brown Fox runs to the USA 42 times\"");
        }
        upload("analysis", document.append("}").toString());
    }


    private List<String> tokens(String body) {
        analysisIndex();
        return analyze("analysis", body).then().statusCode(200).extract().jsonPath().getList("tokens.token",
                String.class);
    }

    @Test
    void anIndexUsingEveryKindOfAnalysisComponentBuildsAndSearches() {
        analysisIndex();
        // A factory Solr could not build would fail the collection, and the search would answer 503.
        assertThat(found("analysis", "{\"search\": \"fox\"}"), contains("1"));

        assertThat(tokens("{\"text\": \"running dogs\", \"analyzer\": \"filter19\"}"), contains("run", "dogs"));
        assertThat(tokens("{\"text\": \"phone <b>quick</b>--fox\", \"analyzer\": \"mapped\"}"),
                contains("fone", "kick", "fox"));
        assertThat(tokens("{\"text\": \"a|and|B\", \"analyzer\": \"pipes\"}"), contains("a", "B"));
        assertThat(tokens("{\"text\": \"the longword\", \"analyzer\": \"short\"}"), contains("longw", "ord"));
        assertThat(tokens("{\"text\": \"x marks\", \"analyzer\": \"stopx\"}"), contains("marks"));
        assertThat(tokens("{\"text\": \"the usa\", \"analyzer\": \"filter22\"}"),
                containsInAnyOrder("the", "usa", "united", "states"));
        // The back side of an edge n-gram filter: the ends of the token.
        assertThat(tokens("{\"text\": \"fox\", \"analyzer\": \"filter4\"}"), contains("x", "ox", "fox"));
        // An analysis can name the index's components by themselves.
        assertThat(tokens("{\"text\": \"a/b/c\", \"tokenizer\": \"t7\"}"), hasSize(greaterThan(0)));
        assertThat(tokens("{\"text\": \"Le Avion\", \"tokenizer\": \"whitespace\","
                + " \"tokenFilters\": [\"lowercase\", \"f20\"]}"), contains("avion"));
        // A filter whose words are a file: the analysis writes the file into the collection before using it.
        assertThat(tokens("{\"text\": \"Foo Bar\", \"tokenizer\": \"whitespace\","
                + " \"tokenFilters\": [\"f21\", \"uppercase\"]}"), contains("BAR"));
    }

    @Test
    void everyPredefinedTokenizerAndTokenFilterAnalyzes() {
        analysisIndex();
        for (String tokenizer : TOKENIZER_NAMES) {
            analyze("analysis", "{\"text\": \"One two\", \"tokenizer\": \"" + tokenizer + "\"}").then()
                .statusCode(200);
        }
        for (String filter : TOKEN_FILTER_NAMES) {
            analyze("analysis", "{\"text\": \"One two\", \"tokenizer\": \"whitespace\", \"tokenFilters\": [\""
                    + filter + "\"], \"charFilters\": [\"html_strip\"]}").then().statusCode(200);
        }
    }

    /**
     * What the SDK test recordings show the predefined components answer (java {@code CustomAnalyzerTests}):
     * {@code text}, the request, then each token as text, start, end and position.
     */
    private static final List<List<Object>> RECORDED = List.of(
            List.of("One two", "\"analyzer\": \"whitespace\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"keyword\"", "One two,0,7,0"),
            List.of("One two", "\"analyzer\": \"simple\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"stop\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"pattern\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"standard.lucene\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"standardasciifolding.lucene\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"en.lucene\"", "on,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"fr.lucene\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"de.lucene\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"analyzer\": \"es.lucene\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"classic\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"edgeNGram\"", "O,0,1,0", "On,0,2,1"),
            List.of("One two", "\"tokenizer\": \"keyword_v2\"", "One two,0,7,0"),
            List.of("One two", "\"tokenizer\": \"letter\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"lowercase\"", "one,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"microsoft_language_tokenizer\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"path_hierarchy_v2\"", "One two,0,7,0"),
            List.of("One two", "\"tokenizer\": \"pattern\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"standard_v2\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"uax_url_email\"", "One,0,3,0", "two,4,7,1"),
            List.of("One two", "\"tokenizer\": \"whitespace\"", "One,0,3,0", "two,4,7,1"),
            List.of("One's <two/>", "\"tokenizer\": \"whitespace\", \"tokenFilters\": [\"apostrophe\"],"
                    + " \"charFilters\": [\"html_strip\"]", "One,0,5,0"));

    @Test
    void thePredefinedComponentsAnalyzeAsTheRecordingsShow() {
        analysisIndex();
        for (List<Object> recorded : RECORDED) {
            List<Map<String, Object>> tokens = analyze("analysis", "{\"text\": \"" + recorded.get(0) + "\", "
                    + recorded.get(1) + "}").then().statusCode(200)
                .body("'@odata.context'", endsWith("$metadata#Microsoft.Azure.Search.V2025_09_01.AnalyzeResult"))
                .extract().jsonPath().getList("tokens");
            List<String> actual = tokens.stream().map(token -> token.get("token") + "," + token.get("startOffset")
                    + "," + token.get("endOffset") + "," + token.get("position")).toList();
            assertThat(String.valueOf(recorded.get(1)), actual,
                    equalTo(recorded.subList(2, recorded.size()).stream().map(String::valueOf).toList()));
        }
        // An nGram tokenizer: every gram of one and two characters, whitespace included.
        assertThat(tokens("{\"text\": \"One two\", \"tokenizer\": \"nGram\"}").subList(0, 6),
                contains("O", "On", "n", "ne", "e", "e "));
    }

    // ── Suggest and autocomplete ─────────────────────────────────────────────

    private static final String STAYS = """
            {"name": "stays", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "name", "type": "Edm.String"},
              {"name": "description", "type": "Edm.String", "analyzer": "en.lucene"},
              {"name": "category", "type": "Edm.String", "filterable": true},
              {"name": "rating", "type": "Edm.Int32", "sortable": true}],
             "suggesters": [{"name": "sg", "searchMode": "analyzingInfixMatching",
              "sourceFields": ["description", "name"]}]}""";

    private boolean staysLoaded;

    /** Loads the suggester's index once, its texts after the SDK recordings' hotels. */
    private void stays() {
        if (staysLoaded) {
            return;
        }
        staysLoaded = true;
        createIndex(STAYS);
        upload("stays", """
                {"id": "1", "name": "Fancy Stay", "category": "Luxury", "rating": 5,
                 "description": "Best hotel in town if you like luxury hotels. They have an amazing infinity pool,\
                 a spa, and a really helpful concierge."},
                {"id": "2", "name": "Secret Point Motel", "category": "Budget", "rating": 3,
                 "description": "The hotel is next to the very police station and has polite staff."},
                {"id": "3", "name": "Modern Stay", "category": "Luxury", "rating": 4,
                 "description": "Very popular hotel in town with modern architecture."},
                {"id": "4", "name": "Countryside Hotel", "category": "Budget", "rating": 2,
                 "description": "Quiet place with a pool and spa."}""");
    }

    private Response suggest(String body) {
        stays();
        return given().contentType("application/json").body(body)
            .when().post(BASE + "/indexes('stays')/docs/search.post.suggest" + API);
    }

    private Response autocomplete(String body) {
        stays();
        return given().contentType("application/json").body(body)
            .when().post(BASE + "/indexes('stays')/docs/search.post.autocomplete" + API);
    }

    private List<String> completions(String body) {
        return autocomplete(body).then().statusCode(200).extract().jsonPath().getList("value.text", String.class);
    }

    @Test
    void aSuggestionCarriesTheWholeMatchingTextAndTheKeyFilteredAndOrdered() {
        suggest("{\"search\": \"hotel\", \"suggesterName\": \"sg\", \"filter\": \"category eq 'Luxury'\","
                + " \"orderby\": \"rating desc\"}").then().statusCode(200)
            .body("value.id", contains("1", "3"))
            .body("value[0].keySet()", contains("@search.text", "id"))
            .body("value[0].'@search.text'", startsWith("Best hotel in town if you like luxury hotels."))
            .body("value[1].'@search.text'", equalTo("Very popular hotel in town with modern architecture."))
            .body("$", not(hasKey("@search.coverage")));
    }

    @Test
    void aSuggestionMarksWholeTermsWithTheHighlightTags() {
        suggest("{\"search\": \"hotel\", \"suggesterName\": \"sg\", \"filter\": \"category eq 'Luxury'\","
                + " \"highlightPreTag\": \"<b>\", \"highlightPostTag\": \"</b>\", \"top\": 1,"
                + " \"orderby\": \"rating desc\", \"minimumCoverage\": 50}").then().statusCode(200)
            .body("'@search.coverage'", equalTo(100.0f))
            .body("value", hasSize(1))
            .body("value[0].'@search.text'", startsWith("Best <b>hotel</b> in town if you like luxury <b>hotels</b>."));
    }

    @Test
    void aSuggestionMatchesConsecutiveTermsEachByItsStart() {
        assertThat(suggested("{\"search\": \"infinity po\", \"suggesterName\": \"sg\"}"), contains("1"));
        // English stems amazing to amaz: the start of the word is found all the same.
        assertThat(suggested("{\"search\": \"amazi\", \"suggesterName\": \"sg\"}"), contains("1"));
        suggest("{\"search\": \"secret po\", \"suggesterName\": \"sg\", \"highlightPreTag\": \"<b>\","
                + " \"highlightPostTag\": \"</b>\"}").then().statusCode(200)
            .body("value.'@search.text'", contains("<b>Secret</b> <b>Point</b> Motel"));
        assertThat(suggested("{\"search\": \"amazing pool\", \"suggesterName\": \"sg\"}"), hasSize(0));
        assertThat(suggested("{\"search\": \"secr poi\", \"suggesterName\": \"sg\"}"), contains("2"));
        suggest("{\"search\": \"secret\", \"suggesterName\": \"sg\", \"select\": \"name,rating\"}")
            .then().statusCode(200)
            .body("value[0].keySet()", contains("@search.text", "name", "rating"))
            .body("value[0].'@search.text'", equalTo("Secret Point Motel"));
        assertThat(suggested("{\"search\": \"luxury\", \"suggesterName\": \"sg\", \"searchFields\": \"name\"}"),
                hasSize(0));
    }

    @Test
    void aFuzzySuggestionAllowsOneEditInTheLastTerm() {
        assertThat(suggested("{\"search\": \"hitel\", \"suggesterName\": \"sg\"}"), hasSize(0));
        assertThat(suggested("{\"search\": \"hitel\", \"suggesterName\": \"sg\", \"fuzzy\": true}"),
                containsInAnyOrder("1", "2", "3", "4"));
        suggest("{\"search\": \"secret piont\", \"suggesterName\": \"sg\", \"fuzzy\": true}")
            .then().statusCode(200).body("value.id", contains("2"))
            .body("value[0].'@search.text'", equalTo("Secret Point Motel"));
        // The words stay consecutive: police follows very in 2, not hotel; punctuation is no edit.
        assertThat(suggested("{\"search\": \"very polise,\", \"suggesterName\": \"sg\", \"fuzzy\": true}"),
                contains("2"));
        assertThat(suggested("{\"search\": \"hotel polise\", \"suggesterName\": \"sg\", \"fuzzy\": true}"),
                hasSize(0));
    }

    private List<String> suggested(String body) {
        return suggest(body).then().statusCode(200).extract().jsonPath().getList("value.id", String.class);
    }

    @Test
    void autocompleteCompletesTheLastTermInAlphabeticalOrder() {
        assertThat(completions("{\"search\": \"po\", \"suggesterName\": \"sg\"}"),
                contains("point", "police", "polite", "pool", "popular"));
        autocomplete("{\"search\": \"very po\", \"suggesterName\": \"sg\", \"autocompleteMode\": \"oneTerm\","
                + " \"top\": 2}").then().statusCode(200)
            .body("value.text", contains("point", "police"))
            .body("value.queryPlusText", contains("very point", "very police"));
        assertThat(completions("{\"search\": \"luxu\", \"suggesterName\": \"sg\", \"searchFields\": \"name\"}"),
                hasSize(0));
        assertThat(completions("{\"search\": \"po\", \"suggesterName\": \"sg\", \"filter\": \"id eq '2'\"}"),
                contains("point", "police", "polite"));
    }

    @Test
    void autocompleteCompletesPairsOfTermsAndTheLastTermInContext() {
        assertThat(completions("{\"search\": \"po\", \"suggesterName\": \"sg\", \"autocompleteMode\": \"twoTerms\"}"),
                contains("point motel", "police station", "polite staff", "pool a", "pool and"));
        autocomplete("{\"search\": \"looking for very po\", \"suggesterName\": \"sg\","
                + " \"autocompleteMode\": \"oneTermWithContext\"}").then().statusCode(200)
            .body("value.text", contains("very police", "very popular"))
            .body("value.queryPlusText", contains("looking for very police", "looking for very popular"));
    }

    @Test
    void fuzzyAutocompleteAddsWholeTermsOneEditAway() {
        assertThat(completions("{\"search\": \"mod\", \"suggesterName\": \"sg\", \"fuzzy\": true}"),
                contains("modern"));
        assertThat(completions("{\"search\": \"hotal\", \"suggesterName\": \"sg\"}"), hasSize(0));
        assertThat(completions("{\"search\": \"hotal\", \"suggesterName\": \"sg\", \"fuzzy\": true}"),
                contains("hotel"));
        assertThat(completions("{\"search\": \"very polit\", \"suggesterName\": \"sg\","
                + " \"autocompleteMode\": \"oneTermWithContext\", \"fuzzy\": true}"), hasSize(0));
    }

    @Test
    void autocompleteMarksTheCompletionWithTheHighlightTags() {
        autocomplete("{\"search\": \"po\", \"suggesterName\": \"sg\", \"filter\": \"id eq '4'\","
                + " \"highlightPreTag\": \"<b>\", \"highlightPostTag\": \"</b>\"}").then().statusCode(200)
            .body("value.text", contains("pool"))
            .body("value.queryPlusText", contains("<b>pool</b>"));
    }

    @Test
    void anUnknownOrMissingSuggesterIsRefusedAsRecorded() {
        suggest("{\"search\": \"hotel\", \"suggesterName\": \"nosuch\"}").then().statusCode(400)
            .body("error.code", equalTo("MissingRequiredParameter"))
            .body("error.message", equalTo("The specified suggester name 'nosuch' does not exist in this index"
                    + " definition.\r\nParameter name: name"))
            .body("error.details[0].code", equalTo("MissingSuggesterName"));
        autocomplete("{\"search\": \"very po\", \"suggesterName\": \"\"}").then().statusCode(400)
            .body("error.message", equalTo("Cannot find fields enabled for suggestions. Please provide a value for"
                    + " 'suggesterName' in the query.\r\nParameter name: suggestions"));
        given().when().get(BASE + "/indexes('stays')/docs/search.suggest" + API + "&search=secret&suggesterName=sg"
                + "&$select=name").then().statusCode(200).body("value[0].name", equalTo("Secret Point Motel"));
    }

    @Test
    void anAliasIsSearchedSuggestedAndAutocompletedAsItsIndex() {
        stays();
        given().contentType("application/json").body("{\"name\": \"lodging\", \"indexes\": [\"stays\"]}")
            .when().post(BASE + "/aliases" + API).then().statusCode(201);
        assertThat(found("lodging", "{\"search\": \"secret\", \"select\": \"id\"}"), contains("2"));
        given().contentType("application/json").body("{\"search\": \"secret\", \"suggesterName\": \"sg\"}")
            .when().post(BASE + "/indexes('lodging')/docs/search.post.suggest" + API).then().statusCode(200)
            .body("value.id", contains("2"));
        given().contentType("application/json").body("{\"search\": \"secr\", \"suggesterName\": \"sg\"}")
            .when().post(BASE + "/indexes('lodging')/docs/search.post.autocomplete" + API).then().statusCode(200)
            .body("value.text", contains("secret"));
        given().when().delete(BASE + "/aliases('lodging')" + API).then().statusCode(204);
    }

    @Test
    void anAnalysisNamingSomethingTheIndexDoesNotHaveIsRefused() {
        analysisIndex();
        analyze("analysis", "{\"text\": \"x\", \"analyzer\": \"nosuch\"}").then().statusCode(400)
            .body("error.message", containsString("'nosuch'"));
        analyze("analysis", "{\"text\": \"x\", \"tokenizer\": \"whitespace\", \"tokenFilters\": [\"nosuch\"]}")
            .then().statusCode(400);
        analyze("nosuchindex", "{\"text\": \"x\", \"analyzer\": \"keyword\"}").then().statusCode(404);
    }

    // ── Vector and hybrid queries ────────────────────────────────────────────

    private boolean vectorsLoaded;

    /**
     * Four documents with 2-dimension vectors under each metric, packed bits compared by hamming, and two 8-dimension
     * fields whose profiles have vectorizers (azureOpenAI, text only; aiServicesVision, images too); and, for the
     * semantic ranker, the five hotels of the .NET semantic recordings (SemanticSearchTest), which have no vectors.
     */
    private void vectors() {
        if (vectorsLoaded) {
            return;
        }
        vectorsLoaded = true;
        createIndex("""
                {"name": "vectors", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "name", "type": "Edm.String"},
                  {"name": "description", "type": "Edm.String"},
                  {"name": "category", "type": "Edm.String", "searchable": false, "filterable": true,
                   "facetable": true},
                  {"name": "rating", "type": "Edm.Double", "sortable": true},
                  {"name": "cos", "type": "Collection(Edm.Single)", "dimensions": 2, "vectorSearchProfile": "pc"},
                  {"name": "euc", "type": "Collection(Edm.Single)", "dimensions": 2, "vectorSearchProfile": "pe"},
                  {"name": "dot", "type": "Collection(Edm.Single)", "dimensions": 2, "vectorSearchProfile": "pd"},
                  {"name": "bits", "type": "Collection(Edm.Byte)", "dimensions": 8, "vectorEncoding": "packedBit",
                   "vectorSearchProfile": "ph"},
                  {"name": "text", "type": "Collection(Edm.Single)", "dimensions": 8, "vectorSearchProfile": "pt"},
                  {"name": "image", "type": "Collection(Edm.Single)", "dimensions": 8, "vectorSearchProfile": "pi"}],
                 "semantic": {"configurations": [{"name": "my-semantic-config", "prioritizedFields": {
                   "titleField": {"fieldName": "name"},
                   "prioritizedContentFields": [{"fieldName": "description"}],
                   "prioritizedKeywordsFields": [{"fieldName": "category"}]}}]},
                 "vectorSearch": {
                  "algorithms": [
                    {"name": "cosine", "kind": "hnsw"},
                    {"name": "euclid", "kind": "hnsw", "hnswParameters": {"metric": "euclidean"}},
                    {"name": "inner", "kind": "hnsw", "hnswParameters": {"metric": "dotProduct"}},
                    {"name": "bits", "kind": "exhaustiveKnn", "exhaustiveKnnParameters": {"metric": "hamming"}}],
                  "profiles": [
                    {"name": "pc", "algorithm": "cosine"}, {"name": "pe", "algorithm": "euclid"},
                    {"name": "pd", "algorithm": "inner"}, {"name": "ph", "algorithm": "bits"},
                    {"name": "pt", "algorithm": "cosine", "vectorizer": "openai"},
                    {"name": "pi", "algorithm": "cosine", "vectorizer": "vision"}],
                  "vectorizers": [
                    {"name": "openai", "kind": "azureOpenAI", "azureOpenAIParameters": {
                      "resourceUri": "https://example.openai.azure.com", "deploymentId": "embed",
                      "modelName": "text-embedding-3-small"}},
                    {"name": "vision", "kind": "aiServicesVision", "aiServicesVisionParameters": {
                      "resourceUri": "https://example.cognitiveservices.azure.com", "modelVersion": "2023-04-15"}}]}}
                """);
        upload("vectors", """
                {"id": "a", "name": "red apple", "category": "fruit", "rating": 4, "cos": [1, 0], "euc": [0, 0],
                 "dot": [1, 0], "bits": [0], "text": [1, 0, 0, 0, 0, 0, 0, 0], "image": [0, 1, 0, 0, 0, 0, 0, 0]},
                {"id": "b", "name": "green apple", "category": "fruit", "rating": 5, "cos": [0.8, 0.6],
                 "euc": [3, 4], "dot": [2, 0], "bits": [1], "text": [0, 1, 0, 0, 0, 0, 0, 0],
                 "image": [1, 0, 0, 0, 0, 0, 0, 0]},
                {"id": "c", "name": "red pepper", "category": "veg", "rating": 3, "cos": [0, 1], "euc": [1, 0],
                 "dot": [0, 1], "bits": [3], "text": [0, 0, 1, 0, 0, 0, 0, 0], "image": [0, 0, 1, 0, 0, 0, 0, 0]},
                {"id": "d", "name": "green bean", "category": "veg", "rating": 1, "cos": [0.6, 0.8], "euc": [0, 2],
                 "dot": [-1, 0], "bits": [255], "text": [0, 0, 0, 1, 0, 0, 0, 0], "image": [0, 0, 0, 1, 0, 0, 0, 0]}""");
        upload("vectors", """
                {"id": "h1", "name": "Fancy Stay", "category": "Luxury", "description":
                 "Best hotel in town if you like luxury hotels. They have an amazing infinity pool, a spa, and a really helpful concierge. The location is perfect -- right downtown, close to all the tourist attractions. We highly recommend this hotel."},
                {"id": "h2", "name": "Roach Motel", "category": "Budget",
                 "description": "Cheapest hotel in town. Infact, a motel."},
                {"id": "h3", "name": "EconoStay", "category": "Budget",
                 "description": "Very popular hotel in town."},
                {"id": "h4", "name": "Modern Stay", "category": "Luxury",
                 "description": "Modern architecture, very polite staff and very clean. Also very affordable."},
                {"id": "h5", "name": "Secret Point", "category": "Boutique", "description":
                 "The hotel is ideally located on the main commercial artery of the city in the heart of New York. A few minutes away is Time's Square and the historic centre of the city, as well as other places of interest that make New York one of America's most attractive and cosmopolitan cities."}""");
    }

    private Response vectorSearch(String body) {
        vectors();
        return search("vectors", body);
    }

    /** The scores of a search's hits, which RestAssured would read as floats. */
    private static List<Double> scores(ValidatableResponse checked) {
        return checked.extract().jsonPath().getList("value.'@search.score'", Double.class);
    }

    private static String vector(String field, String values, int k) {
        return "{\"kind\": \"vector\", \"fields\": \"" + field + "\", \"vector\": " + values + ", \"k\": " + k + "}";
    }

    @Test
    void theRecordedVectorQueriesAnswerTheRecordedScores() throws Exception {
        JsonPath fixture;
        try (InputStream in = getClass().getResourceAsStream("/search/recorded-vector-hotels.json")) {
            fixture = JsonPath.from(in);
        }
        Map<String, Object> index = fixture.getMap("index");
        given().contentType("application/json").body(index).when().post(BASE + "/indexes" + API)
            .then().statusCode(201);
        given().contentType("application/json").body(Map.of("value", fixture.getList("documents")))
            .when().post(BASE + "/indexes('recorded')/docs/search.index" + API).then().statusCode(200);
        for (Map<String, Object> recorded : fixture.<Map<String, Object>>getList("cases")) {
            if (((Map<?, ?>) recorded.get("request")).containsKey("search")) {
                // The text query's own ranking differs (how Azure adds up the fields' BM25 scores is not documented),
                // so a hybrid recording fuses other ranks; aHybridQueryFuses... checks the fusion itself.
                continue;
            }
            List<Map<String, Object>> hits = given().contentType("application/json").body(recorded.get("request"))
                .when().post(BASE + "/indexes('recorded')/docs/search.post.search" + API).then().statusCode(200)
                .extract().jsonPath().getList("value");
            @SuppressWarnings("unchecked")
            List<List<Object>> expected = (List<List<Object>>) recorded.get("expected");
            String which = String.valueOf(recorded.get("recording"));
            assertThat(which, hits, hasSize(expected.size()));
            Map<String, Double> scores = hits.stream().collect(Collectors.toMap(hit -> (String) hit.get("HotelId"),
                    hit -> ((Number) hit.get("@search.score")).doubleValue()));
            for (int i = 0; i < expected.size(); i++) {
                String id = (String) expected.get(i).get(0);
                double score = ((Number) expected.get(i).get(1)).doubleValue();
                assertThat(which + " " + id, scores.get(id), closeTo(score, 1e-5));
                // Documents that tie may come in either order; the others come in the recorded one.
                double shown = ((Number) hits.get(i).get("@search.score")).doubleValue();
                assertThat(which + " rank " + i, shown, closeTo(score, 1e-5));
            }
        }
    }

    @Test
    void eachMetricScoresAsAzureDoesAndTheNearestComeFirst() {
        assertThat(scores(vectorSearch("{\"vectorQueries\": [" + vector("cos", "[1, 0]", 4) + "], \"select\": \"id\"}")
            .then().statusCode(200).body("value.id", contains("a", "b", "d", "c"))),
                contains(closeTo(1.0, 1e-5), closeTo(1 / 1.2, 1e-5), closeTo(1 / 1.4, 1e-5), closeTo(0.5, 1e-5)));
        assertThat(scores(vectorSearch("{\"vectorQueries\": [" + vector("euc", "[0, 0]", 4) + "], \"select\": \"id\"}")
            .then().statusCode(200).body("value.id", contains("a", "c", "d", "b"))),
                contains(closeTo(1.0, 1e-5), closeTo(0.5, 1e-5), closeTo(1 / 3.0, 1e-5), closeTo(1 / 6.0, 1e-5)));
        assertThat(scores(vectorSearch("{\"vectorQueries\": [" + vector("dot", "[1, 0]", 4) + "], \"select\": \"id\"}")
            .then().statusCode(200).body("value.id", contains("b", "a", "c", "d"))),
                contains(closeTo(2.0, 1e-6), closeTo(1.0, 1e-6), closeTo(0.5, 1e-6), closeTo(1 / 3.0, 1e-6)));
        assertThat(scores(vectorSearch("{\"vectorQueries\": [" + vector("bits", "[0]", 4) + "], \"select\": \"id\"}")
            .then().statusCode(200).body("value.id", contains("a", "b", "c", "d"))),
                contains(closeTo(1.0, 1e-6), closeTo(0.5, 1e-6), closeTo(1 / 3.0, 1e-6), closeTo(1 / 9.0, 1e-6)));
        // An exhaustive query compares every vector exactly, with the same scores.
        assertThat(scores(vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\":"
                + " [1, 0], \"k\": 2, \"exhaustive\": true}], \"select\": \"id\", \"count\": true}").then().statusCode(200)
            .body("'@odata.count'", equalTo(2)).body("value.id", contains("a", "b"))),
                contains(closeTo(1.0, 1e-6), closeTo(1 / 1.2, 1e-6)));
    }

    @Test
    void aFilterAppliesBeforeTheNearestNeighboursUnlessThePostFilterModeAsksForAfter() {
        String query = vector("cos", "[1, 0]", 2);
        vectorSearch("{\"vectorQueries\": [" + query + "], \"filter\": \"category eq 'veg'\", \"select\": \"id\"}")
            .then().statusCode(200).body("value.id", contains("d", "c"));
        vectorSearch("{\"vectorQueries\": [" + query + "], \"filter\": \"category eq 'veg'\","
                + " \"vectorFilterMode\": \"postFilter\", \"select\": \"id\"}")
            .then().statusCode(200).body("value", empty());
        vectorSearch("{\"vectorQueries\": [" + vector("bits", "[0]", 2) + "], \"filter\": \"category eq 'veg'\","
                + " \"vectorFilterMode\": \"postFilter\", \"select\": \"id\"}")
            .then().statusCode(200).body("value", empty());
        // Recorded (Java vectorSearchWithStrictPostFilterMode): the stable enum lists it, this api-version refuses it.
        vectorSearch("{\"vectorQueries\": [" + query + "], \"vectorFilterMode\": \"strictPostFilter\"}").then()
            .statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.message", equalTo("The selected filter mode 'StrictPostFilter' is not supported in this API"
                    + " version.\r\nParameter name: vectorFilterMode"))
            .body("error.details[0].code", equalTo("InvalidVectorQuery"));
        // A preview api-version serves it: the global top k, then the filter, as postFilter on one shard.
        vectors();
        given().contentType("application/json").body("{\"vectorQueries\": [" + query + "], \"filter\":"
                + " \"category eq 'veg'\", \"vectorFilterMode\": \"strictPostFilter\", \"select\": \"id\"}")
            .when().post(BASE + "/indexes('vectors')/docs/search.post.search?api-version=2025-11-01-preview")
            .then().statusCode(200).body("value", empty());
        // A query's filterOverride stands in for the request's filter.
        // Sorting and faceting take the fused documents as each query admitted them.
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\": [1, 0], \"k\": 1,"
                + " \"filterOverride\": \"id eq 'c'\"}], \"filter\": \"category eq 'fruit'\", \"select\": \"id\","
                + " \"orderby\": \"rating desc\", \"facets\": [\"category\"]}")
            .then().statusCode(200).body("value.id", contains("c"))
            .body("'@search.facets'.category.value", contains("veg"));
        // An exhaustive query filters after its exact nearest neighbours too.
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\": [1, 0], \"k\": 3,"
                + " \"exhaustive\": true}], \"filter\": \"category eq 'veg'\", \"vectorFilterMode\": \"postFilter\","
                + " \"select\": \"id\"}").then().statusCode(200).body("value.id", contains("d"));
    }

    @Test
    void severalListsFuseByReciprocalRankWithTheirWeightsAfterTheirThresholds() {
        assertThat(scores(vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\":"
                + " [0, 1], \"k\": 1, \"weight\": 2}, " + vector("cos", "[1, 0]", 1) + "], \"select\": \"id\"}").then()
            .statusCode(200).body("value.id", contains("c", "a"))),
                contains(closeTo(2 / 60.0, 1e-6), closeTo(1 / 60.0, 1e-6)));
        // Each field of one query is a list of its own.
        assertThat(scores(vectorSearch("{\"vectorQueries\": [" + vector("cos,euc", "[1, 0]", 1) + "], \"select\":"
                + " \"id\"}").then().statusCode(200).body("value.id", containsInAnyOrder("a", "c"))),
                everyItem(closeTo(1 / 60.0, 1e-6)));
        // A threshold drops a list's matches below it, on the metric's own value or on the score.
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\": [1, 0], \"k\": 4,"
                + " \"threshold\": {\"kind\": \"vectorSimilarity\", \"value\": 0.7}}], \"select\": \"id\"}").then()
            .statusCode(200).body("value.id", contains("a", "b"));
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"euc\", \"vector\": [0, 0], \"k\": 4,"
                + " \"threshold\": {\"kind\": \"vectorSimilarity\", \"value\": 1.5}}], \"select\": \"id\"}").then()
            .statusCode(200).body("value.id", contains("a", "c"));
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\": [1, 0], \"k\": 4,"
                + " \"threshold\": {\"kind\": \"searchScore\", \"value\": 0.8}}], \"select\": \"id\"}").then()
            .statusCode(200).body("value.id", contains("a", "b"));
    }

    @Test
    void aHybridQueryFusesTheTextMatchesAndCountsFacetsOrdersAndHighlightsTheFusedDocuments() {
        String hybrid = "{\"search\": \"red apple\", \"searchMode\": \"all\", \"vectorQueries\": ["
                + vector("cos", "[1, 0]", 2) + "], \"select\": \"id\", \"count\": true";
        assertThat(scores(vectorSearch(hybrid + "}").then().statusCode(200)),
                contains(closeTo(2 / 60.0, 1e-6), closeTo(1 / 61.0, 1e-6)));
        JsonPath debugged = vectorSearch(hybrid + ", \"highlight\": \"name\", \"facets\": [\"category\"],"
                + " \"debug\": \"vector\"}").then().statusCode(200)
            .body("'@odata.count'", equalTo(2))
            .body("value.id", contains("a", "b"))
            .body("value[0].'@search.highlights'.name", contains("<em>red</em> <em>apple</em>"))
            .body("value[1]", not(hasKey("@search.highlights")))
            .body("'@search.facets'.category.value", contains("fruit"))
            .body("'@search.facets'.category.count", contains(2))
            .body("value[0].'@search.documentDebugInfo'.vectors.subscores.text.searchScore", greaterThan(0f))
            .body("value[1].'@search.documentDebugInfo'.vectors.subscores", not(hasKey("text")))
            .extract().jsonPath();
        assertThat(debugged.getDouble("value[0].'@search.documentDebugInfo'.vectors.subscores.vectors[0].cos"
                + ".vectorSimilarity"), closeTo(1.0, 1e-5));
        vectorSearch(hybrid + ", \"orderby\": \"rating desc\"}").then().statusCode(200)
            .body("value.id", contains("b", "a"));
        vectorSearch(hybrid + ", \"top\": 1, \"skip\": 1}").then().statusCode(200).body("value.id", contains("b"));
    }

    /**
     * An indexer reads a blob, splits and embeds it with a skillset, and projects the chunks into an index whose
     * vectorizer embeds a text query the same way, so the query finds the chunk with its words.
     */
    @Test
    void anIndexersProjectedChunksAreFoundByATextVectorQuery() throws InterruptedException {
        createIndex("""
                {"name": "chunks", "fields": [
                  {"name": "chunk_id", "type": "Edm.String", "key": true, "analyzer": "keyword"},
                  {"name": "parent_id", "type": "Edm.String", "filterable": true},
                  {"name": "chunk", "type": "Edm.String"},
                  {"name": "vector", "type": "Collection(Edm.Single)", "searchable": true, "dimensions": 16,
                   "vectorSearchProfile": "p"}],
                 "vectorSearch": {
                   "profiles": [{"name": "p", "algorithm": "a", "vectorizer": "openai"}],
                   "algorithms": [{"name": "a", "kind": "hnsw"}],
                   "vectorizers": [{"name": "openai", "kind": "azureOpenAI", "azureOpenAIParameters": {
                     "resourceUri": "https://example.openai.azure.com", "deploymentId": "embed",
                     "modelName": "text-embedding-3-small"}}]}}""");
        given().put("/devstoreaccount1/chunkdocs?restype=container").then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").header("x-ms-blob-content-type", "text/plain")
            .body("Green pears ripen slowly. A red apple fell down. Blue plums taste sweet.")
            .put("/devstoreaccount1/chunkdocs/fruit.txt").then().statusCode(201);
        given().contentType("application/json").body("""
                {"name": "fruitblobs", "type": "azureblob", "container": {"name": "chunkdocs"},
                 "credentials": {"connectionString": "UseDevelopmentStorage=true"}}""")
            .post(BASE + "/datasources" + API).then().statusCode(201);
        given().contentType("application/json").body("""
                {"name": "chunker", "skills": [
                  {"@odata.type": "#Microsoft.Skills.Text.SplitSkill", "textSplitMode": "sentences",
                   "inputs": [{"name": "text", "source": "/document/content"}],
                   "outputs": [{"name": "textItems", "targetName": "pages"}]},
                  {"@odata.type": "#Microsoft.Skills.Text.AzureOpenAIEmbeddingSkill", "context": "/document/pages/*",
                   "dimensions": 16, "inputs": [{"name": "text", "source": "/document/pages/*"}],
                   "outputs": [{"name": "embedding", "targetName": "vector"}]}],
                 "indexProjections": {"selectors": [{"targetIndexName": "chunks", "parentKeyFieldName": "parent_id",
                   "sourceContext": "/document/pages/*",
                   "mappings": [{"name": "chunk", "source": "/document/pages/*"},
                                {"name": "vector", "source": "/document/pages/*/vector"}]}],
                   "parameters": {"projectionMode": "skipIndexingParentDocuments"}}}""")
            .post(BASE + "/skillsets" + API).then().statusCode(201);
        given().contentType("application/json").body("""
                {"name": "fruitindexer", "dataSourceName": "fruitblobs", "targetIndexName": "chunks",
                 "skillsetName": "chunker",
                 "fieldMappings": [{"sourceFieldName": "metadata_storage_path", "targetFieldName": "chunk_id",
                                    "mappingFunction": {"name": "base64Encode"}}]}""")
            .post(BASE + "/indexers" + API).then().statusCode(201);

        String status = null;
        for (int i = 0; i < 200 && (status == null || "inProgress".equals(status)); i++) {
            Thread.sleep(25);
            status = given().get(BASE + "/indexers('fruitindexer')/search.status" + API).then().statusCode(200)
                .extract().jsonPath().getString("lastResult.status");
        }
        assertThat(status, equalTo("success"));
        search("chunks", "{\"vectorQueries\": [{\"kind\": \"text\", \"text\": \"a red apple fell down\","
                + " \"fields\": \"vector\", \"k\": 1}], \"select\": \"chunk\"}").then().statusCode(200)
            .body("value.chunk", contains("A red apple fell down."));
    }

    @Test
    void textAndImageQueriesAreVectorizedByTheFieldsVectorizer() {
        String text = "{\"vectorQueries\": [{\"kind\": \"text\", \"text\": \"a red apple\", \"fields\": \"text\","
                + " \"k\": 2}], \"select\": \"id\"}";
        List<String> first = vectorSearch(text).then().statusCode(200).extract().jsonPath().getList("value.id");
        assertThat(first, hasSize(2));
        assertThat(vectorSearch(text).then().extract().jsonPath().getList("value.id"), equalTo(first));
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"imageBinary\", \"base64Image\": \"iVBORw0KGgo=\","
                + " \"fields\": \"image\", \"k\": 3}], \"select\": \"id\"}").then().statusCode(200)
            .body("value", hasSize(3));
        vectorSearch("{\"vectorQueries\": [{\"kind\": \"imageBinary\", \"base64Image\": \"iVBORw0KGgo=\","
                + " \"fields\": \"text\"}]}").then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.details[0].code", equalTo("InvalidVectorQuery"))
            .body("error.message", containsString("'azureOpenAI', which vectorizes text only"));
    }

    // ── The semantic ranker ──────────────────────────────────────────────────

    private static final String QUESTION = "Is there any hotel located on the main commercial artery of the city in"
            + " the heart of New York?";

    @Test
    void theSemanticRankerPutsTheAnsweringDocumentFirstWithCaptionsAndAnswersAsRecorded() {
        JsonPath answer = vectorSearch("{\"queryType\": \"semantic\", \"search\": \"" + QUESTION + "\","
                + " \"semanticConfiguration\": \"my-semantic-config\", \"answers\": \"extractive\","
                + " \"captions\": \"extractive|highlight-True\", \"select\": \"id\", \"count\": true}").then()
            .statusCode(200)
            .body("'@odata.count'", equalTo(4))
            .body("value.id", containsInAnyOrder("h1", "h2", "h3", "h5"))
            .body("value[0].id", equalTo("h5"))
            .body("value[0].'@search.captions'[0].text", startsWith("The hotel is ideally located on the main"
                    + " commercial artery of the city in the heart of New York. A few minutes away"))
            .body("value[0].'@search.captions'[0].highlights", startsWith("<em>The hotel is ideally located"))
            .body("value[1].'@search.captions'[0].highlights", anyOf(equalTo(""), containsString("<em>")))
            .body("'@search.answers'", hasSize(1))
            .body("'@search.answers'[0].key", equalTo("h5"))
            .body("'@search.answers'[0].text", equalTo("The hotel is ideally located on the main commercial artery"
                    + " of the city in the heart of New York."))
            .extract().jsonPath();
        List<Double> reranker = answer.getList("value.'@search.rerankerScore'", Double.class);
        assertThat(reranker, hasSize(answer.getList("value").size()));
        assertThat(reranker, everyItem(anyOf(equalTo(0.0), greaterThan(0.0))));
        assertThat(reranker.getFirst(), greaterThan(reranker.get(1)));
        assertThat(reranker, everyItem(lessThanOrEqualTo(4.0)));
        assertThat(answer.getList("value.'@search.score'", Double.class), everyItem(greaterThan(0.0)));

        // Recorded (.NET SearchUsingSemanticQuery): a semanticQuery reranks what the search found, with no queryType.
        vectorSearch("{\"search\": \"Luxury hotel\", \"semanticConfiguration\": \"my-semantic-config\","
                + " \"semanticQuery\": \"" + QUESTION + "\", \"select\": \"id\"}").then().statusCode(200)
            .body("value[0].id", equalTo("h5"))
            .body("'@search.answers'", empty())
            .body("value[0]", not(hasKey("@search.captions")));
    }

    @Test
    void aSemanticPageIsTakenFromTheRerankedMatchesAndDebugShowsTheRankersInput() {
        List<String> all = vectorSearch("{\"queryType\": \"semantic\", \"search\": \"hotel\","
                + " \"select\": \"id\"}").then().statusCode(200).extract().jsonPath().getList("value.id");
        assertThat(all, hasSize(4));
        assertThat(vectorSearch("{\"queryType\": \"semantic\", \"search\": \"hotel\", \"select\": \"id\","
                + " \"skip\": 1, \"top\": 2}").then().statusCode(200).extract().jsonPath().getList("value.id"),
                equalTo(all.subList(1, 3)));
        vectorSearch("{\"queryType\": \"semantic\", \"search\": \"luxury\", \"debug\": \"semantic\","
                + " \"select\": \"id\"}").then().statusCode(200)
            .body("value[0].id", equalTo("h1"))
            .body("value[0].'@search.documentDebugInfo'.semantic.titleField.name", equalTo("name"))
            .body("value[0].'@search.documentDebugInfo'.semantic.contentFields[0].state", equalTo("used"))
            .body("value[0].'@search.documentDebugInfo'.semantic.rerankerInput.title", equalTo("Fancy Stay"))
            .body("value[0].'@search.documentDebugInfo'.semantic.rerankerInput.keywords", equalTo("Luxury"))
            .body("value[0].'@search.documentDebugInfo'", hasKey("vectors"));
    }

    @Test
    void aHybridQueryIsRerankedByTheSemanticRanker() {
        vectorSearch("{\"queryType\": \"semantic\", \"search\": \"" + QUESTION + "\", \"vectorQueries\": ["
                + "{\"kind\": \"vector\", \"fields\": \"cos\", \"vector\": [1, 0], \"k\": 3}], \"select\": \"id\"}")
            .then().statusCode(200)
            .body("value[0].id", equalTo("h5"))
            .body("value.'@search.rerankerScore'", everyItem(not(nullValue())));
    }
}
