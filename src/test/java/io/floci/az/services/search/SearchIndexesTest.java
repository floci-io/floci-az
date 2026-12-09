package io.floci.az.services.search;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Index management on the search data plane. The operations, status codes and property names are the ones of the
 * data-plane spec ({@code searchservice.json}, 2025-09-01) and its examples.
 */
@QuarkusTest
@DisplayName("Azure AI Search: index management")
class SearchIndexesTest {

    private static final String SERVICE = "indexsvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2025-09-01";
    private static final String ARM_API = "?api-version=2025-05-01";
    private static final String ARM_SERVICE = "/subscriptions/5ea4c400-0000-4000-8000-000000000002/resourceGroups/rg"
            + "/providers/Microsoft.Search/searchServices/" + SERVICE;
    private static final String ETAG_PATTERN = "\"0x[0-9A-F]+\"";

    private static final String HOTELS = """
            {"name": "hotels",
             "description": "Hotels to stay in",
             "fields": [
               {"name": "id", "type": "Edm.String", "key": true},
               {"name": "name", "type": "Edm.String", "analyzer": "en.lucene", "sortable": false},
               {"name": "rating", "type": "Edm.Double", "facetable": false},
               {"name": "tags", "type": "Collection(Edm.String)"},
               {"name": "location", "type": "Edm.GeographyPoint"},
               {"name": "address", "type": "Edm.ComplexType", "fields": [
                 {"name": "street", "type": "Edm.String"},
                 {"name": "city", "type": "Edm.String", "searchable": false}]},
               {"name": "embedding", "type": "Collection(Edm.Single)", "dimensions": 4,
                "vectorSearchProfile": "profile1"}],
             "scoringProfiles": [{"name": "boostName", "text": {"weights": {"name": 3.0}}}],
             "defaultScoringProfile": "boostName",
             "corsOptions": {"allowedOrigins": ["https://example.com"], "maxAgeInSeconds": 60},
             "suggesters": [{"name": "sg", "searchMode": "analyzingInfixMatching", "sourceFields": ["name"]}],
             "semantic": {"configurations": [{"name": "sem", "prioritizedFields":
               {"titleField": {"fieldName": "name"}}}]},
             "vectorSearch": {"profiles": [{"name": "profile1", "algorithm": "hnsw1"}],
                              "algorithms": [{"name": "hnsw1", "kind": "hnsw"}]}}""";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String minimal(String name) {
        return "{\"name\": \"" + name + "\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}]}";
    }

    private static String described(String name, String description) {
        return "{\"name\": \"" + name + "\", \"description\": \"" + description + "\","
                + " \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}]}";
    }

    private static String withFields(String name, String fields) {
        return "{\"name\": \"" + name + "\", \"fields\": [" + fields + "]}";
    }

    /** An index with a key, the fields given, and a vector search profile {@code p} for them to use. */
    private static String withVectorProfile(String name, String fields) {
        return "{\"name\": \"" + name + "\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}, "
                + fields + "], \"vectorSearch\": {\"profiles\": [{\"name\": \"p\", \"algorithm\": \"a\"}],"
                + " \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\"}]}}";
    }

    /** An index with a key, the fields given, and the {@code vectorSearch} section's lists given. */
    private static String withVectorSection(String name, String fields, String lists) {
        return "{\"name\": \"" + name + "\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}, "
                + fields + "], \"vectorSearch\": {" + lists + "}}";
    }

    /** A vector field of 4 dimensions on profile {@code p}, with {@code attributes} added. */
    private static String vector(String attributes) {
        return "{\"name\": \"v\", \"type\": \"Collection(Edm.Single)\", \"dimensions\": 4,"
                + " \"vectorSearchProfile\": \"p\"" + attributes + "}";
    }

    private static Response post(String body) {
        return given().contentType("application/json").body(body).when().post(BASE + "/indexes" + API);
    }

    private static Response put(String name, String body) {
        return given().contentType("application/json").header("Prefer", "return=representation").body(body)
                .when().put(BASE + "/indexes('" + name + "')" + API);
    }

    private static Response get(String name) {
        return given().when().get(BASE + "/indexes('" + name + "')" + API);
    }

    @Test
    void creatingAnIndexAnswersItsDefinitionWithTheDefaultsFilledIn() {
        post(HOTELS).then().statusCode(201)
            .contentType(containsString("application/json"))
            .header("Location", endsWith(BASE + "/indexes('hotels')" + API))
            .header("ETag", matchesPattern(ETAG_PATTERN))
            .body("'@odata.context'", endsWith(BASE + "/$metadata#indexes/$entity"))
            .body("'@odata.etag'", matchesPattern(ETAG_PATTERN))
            .body("name", equalTo("hotels"))
            .body("description", equalTo("Hotels to stay in"))
            .body("fields.name", contains("id", "name", "rating", "tags", "location", "address", "embedding"))
            // A string key: every attribute defaults to true, as in the spec's example answer.
            .body("fields[0].key", equalTo(true))
            .body("fields[0].searchable", equalTo(true))
            .body("fields[0].filterable", equalTo(true))
            .body("fields[0].retrievable", equalTo(true))
            .body("fields[0].stored", equalTo(true))
            .body("fields[0].sortable", equalTo(true))
            .body("fields[0].facetable", equalTo(true))
            .body("fields[0].synonymMaps", empty())
            // Azure answers every attribute of a simple field, null when unset, in this order.
            .body("fields[0].keySet()", contains("name", "type", "searchable", "filterable", "retrievable", "stored",
                    "sortable", "facetable", "key", "indexAnalyzer", "searchAnalyzer", "analyzer", "normalizer",
                    "dimensions", "vectorSearchProfile", "vectorEncoding", "synonymMaps"))
            .body("fields[0].analyzer", nullValue())
            .body("fields[0].dimensions", nullValue())
            // What the client sent wins over a default.
            .body("fields[1].sortable", equalTo(false))
            .body("fields[1].analyzer", equalTo("en.lucene"))
            .body("fields[1].key", equalTo(false))
            // Only strings are searchable by default.
            .body("fields[2].searchable", equalTo(false))
            .body("fields[2].filterable", equalTo(true))
            .body("fields[2].facetable", equalTo(false))
            // A collection is not sortable, and a point is not facetable.
            .body("fields[3].searchable", equalTo(true))
            .body("fields[3].sortable", equalTo(false))
            .body("fields[4].facetable", equalTo(false))
            // A complex field has sub-fields and no attributes of its own.
            .body("fields[5].keySet()", contains("name", "type", "fields"))
            .body("fields[5].fields.name", contains("street", "city"))
            .body("fields[5].fields[0].searchable", equalTo(true))
            .body("fields[5].fields[1].searchable", equalTo(false))
            // A vector field, as the spec's example answers one.
            .body("fields[6].searchable", equalTo(true))
            .body("fields[6].filterable", equalTo(false))
            .body("fields[6].sortable", equalTo(false))
            .body("fields[6].facetable", equalTo(false))
            // The spec: retrievable "Default is true for simple fields, false for vector fields".
            .body("fields[6].retrievable", equalTo(false))
            .body("fields[6].stored", equalTo(true))
            .body("fields[6].dimensions", equalTo(4))
            .body("fields[6].vectorSearchProfile", equalTo("profile1"));
    }

    @Test
    void aMinimalIndexAnswersTheSectionsItDidNotSend() {
        post(minimal("plain")).then().statusCode(201)
            .body("keySet()", contains("@odata.context", "@odata.etag", "name", "description",
                    "defaultScoringProfile", "fields", "scoringProfiles", "corsOptions", "suggesters", "analyzers",
                    "normalizers", "tokenizers", "tokenFilters", "charFilters", "encryptionKey", "similarity",
                    "semantic", "vectorSearch"))
            .body("description", nullValue())
            .body("scoringProfiles", empty())
            .body("suggesters", empty())
            .body("analyzers", empty())
            .body("tokenizers", empty())
            .body("tokenFilters", empty())
            .body("charFilters", empty())
            .body("normalizers", empty())
            .body("defaultScoringProfile", nullValue())
            .body("corsOptions", nullValue())
            .body("encryptionKey", nullValue())
            .body("semantic", nullValue())
            .body("vectorSearch", nullValue())
            .body("similarity.'@odata.type'", equalTo("#Microsoft.Azure.Search.BM25Similarity"));
    }

    @Test
    void theSectionsFlociAzDoesNotActOnComeBackAsTheyWereSent() {
        post(HOTELS).then().statusCode(201);

        get("hotels").then().statusCode(200)
            .body("scoringProfiles[0].name", equalTo("boostName"))
            .body("scoringProfiles[0].text.weights.name", equalTo(3.0f))
            .body("defaultScoringProfile", equalTo("boostName"))
            .body("corsOptions.allowedOrigins", contains("https://example.com"))
            .body("corsOptions.maxAgeInSeconds", equalTo(60))
            .body("suggesters[0].sourceFields", contains("name"))
            .body("semantic.configurations[0].prioritizedFields.titleField.fieldName", equalTo("name"))
            .body("vectorSearch.profiles[0].algorithm", equalTo("hnsw1"))
            .body("vectorSearch.algorithms[0].kind", equalTo("hnsw"));
    }

    @Test
    void theVectorSearchSectionAndCustomAnalyzersGetTheDefaultsAzureFillsIn() {
        String body = "{\"name\": \"filled\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}],"
                + " \"analyzers\": [{\"@odata.type\": \"#Microsoft.Azure.Search.CustomAnalyzer\", \"name\": \"a\","
                + " \"tokenizer\": \"standard_v2\"}],"
                + " \"vectorSearch\": {\"profiles\": [{\"name\": \"p\", \"algorithm\": \"h\"}],"
                + " \"algorithms\": [{\"name\": \"h\", \"kind\": \"hnsw\", \"hnswParameters\": {\"metric\": \"dotProduct\"}},"
                + " {\"name\": \"e\", \"kind\": \"exhaustiveKnn\"}]}}";
        post(body).then().statusCode(201)
            .body("analyzers[0].tokenFilters", empty())
            .body("analyzers[0].charFilters", empty())
            .body("vectorSearch.keySet()", contains("algorithms", "profiles", "vectorizers", "compressions"))
            .body("vectorSearch.vectorizers", empty())
            .body("vectorSearch.compressions", empty())
            .body("vectorSearch.profiles[0]", hasKey("vectorizer"))
            .body("vectorSearch.profiles[0].compression", nullValue())
            // The metric that was sent stays; the rest are Azure's defaults.
            .body("vectorSearch.algorithms[0].hnswParameters.metric", equalTo("dotProduct"))
            .body("vectorSearch.algorithms[0].hnswParameters.m", equalTo(4))
            .body("vectorSearch.algorithms[0].hnswParameters.efConstruction", equalTo(400))
            .body("vectorSearch.algorithms[0].hnswParameters.efSearch", equalTo(500))
            .body("vectorSearch.algorithms[0]", hasKey("exhaustiveKnnParameters"))
            .body("vectorSearch.algorithms[1].exhaustiveKnnParameters.metric", equalTo("cosine"));
    }

    @Test
    void aPropertyOfANewerApiVersionComesBackAsItWasSentOnTheIndexAFieldOrAComplexField() {
        String body = "{\"name\": \"newer\", \"somethingNew\": {\"mode\": \"on\"},"
                + " \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true, \"fieldNew\": 7},"
                + " {\"name\": \"address\", \"type\": \"Edm.ComplexType\", \"fieldNew\": 8,"
                + " \"fields\": [{\"name\": \"city\", \"type\": \"Edm.String\"}]}]}";
        post(body).then().statusCode(201)
            .body("somethingNew.mode", equalTo("on"))
            .body("fields[0].fieldNew", equalTo(7))
            .body("fields[1].fieldNew", equalTo(8))
            .body("fields[1]", not(hasKey("searchable")));
    }

    @Test
    void anIndexIsReadInBothUrlFormsAndOnTheServicesOwnHost() {
        post(minimal("forms")).then().statusCode(201);

        get("forms").then().statusCode(200).body("name", equalTo("forms"));
        given().when().get(BASE + "/indexes/forms" + API).then().statusCode(200).body("name", equalTo("forms"));
        given().header("Host", SERVICE + ".search.windows.net").when().get("/indexes('forms')" + API)
            .then().statusCode(200)
            .body("name", equalTo("forms"))
            .body("'@odata.context'", endsWith(SERVICE + ".search.windows.net/$metadata#indexes/$entity"));
        get("missing").then().statusCode(404)
            .body("error.code", equalTo(""))
            .body("error.message", containsString("'missing'"));
    }

    @Test
    void indexesAreKeptPerService() {
        post(minimal("mine")).then().statusCode(201);

        given().when().get("/othersvc-search/indexes('mine')" + API).then().statusCode(404);
        given().when().get("/othersvc-search/indexes" + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void listingAnswersEveryIndexByNameAndSelectNarrowsIt() {
        post(minimal("zebra")).then().statusCode(201);
        post(minimal("alpha")).then().statusCode(201);

        given().when().get(BASE + "/indexes" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith("/$metadata#indexes"))
            .body("value.name", contains("alpha", "zebra"))
            .body("value[0].'@odata.etag'", matchesPattern(ETAG_PATTERN))
            .body("value[0].fields", hasSize(1));
        given().queryParam("$select", "name").when().get(BASE + "/indexes" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith("/$metadata#indexes(name)"))
            .body("value.name", contains("alpha", "zebra"))
            .body("value[0]", not(hasKey("fields")))
            .body("value[0]", not(hasKey("@odata.etag")));
        given().queryParam("$select", "*").when().get(BASE + "/indexes" + API).then().statusCode(200)
            .body("value[0].fields", hasSize(1));
    }

    @Test
    void aPutCreatesAnIndexAndThenUpdatesItUnderANewEtag() {
        String created = put("put-me", minimal("put-me")).then().statusCode(201)
            .header("Location", endsWith("/indexes('put-me')" + API))
            .extract().path("'@odata.etag'");

        String updated = put("put-me", "{\"name\": \"put-me\", \"description\": \"second\","
                + " \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}]}")
            .then().statusCode(200)
            .body("description", equalTo("second"))
            .extract().path("'@odata.etag'");

        assertNotEquals(created, updated);
        get("put-me").then().statusCode(200)
            .body("description", equalTo("second"))
            .body("'@odata.etag'", equalTo(updated));
    }

    @Test
    void creatingANameThatIsTakenIsABadRequestAsOnAzure() {
        post(minimal("taken")).then().statusCode(201);

        post(minimal("taken")).then().statusCode(400)
            .body("error.code", equalTo("ResourceNameAlreadyInUse"))
            .body("error.message", equalTo("Cannot create index 'taken' because it already exists."))
            .body("error.details[0].code", equalTo("CannotCreateExistingIndex"));
    }

    @Test
    void anUpdateThatChangesNothingKeepsTheEtagAndAnswersWithoutOne() {
        String etag = post(minimal("same")).then().statusCode(201).extract().path("'@odata.etag'");

        put("same", minimal("same")).then().statusCode(200)
            .header("ETag", nullValue())
            .body("$", not(hasKey("@odata.etag")))
            .body("name", equalTo("same"));
        get("same").then().statusCode(200).body("'@odata.etag'", equalTo(etag));
    }

    @Test
    void theEtagConditionsOfAPutAreHonoured() {
        String etag = post(minimal("guarded")).then().statusCode(201).extract().path("'@odata.etag'");

        // If-None-Match: * creates only.
        given().contentType("application/json").header("If-None-Match", "*").body(minimal("guarded"))
            .when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(412).body("error.code", equalTo(""));
        // If-Match: * updates only.
        given().contentType("application/json").header("If-Match", "*").body(minimal("absent"))
            .when().put(BASE + "/indexes('absent')" + API)
            .then().statusCode(412);
        given().contentType("application/json").header("If-Match", "\"0xDEAD\"").body(minimal("guarded"))
            .when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(412);

        // The stored tag passes as the body carries it, quoted, and the write replaces it.
        String next = given().contentType("application/json").header("If-Match", etag)
            .body(described("guarded", "second")).when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(200).extract().path("'@odata.etag'");
        assertNotEquals(etag, next);
        given().contentType("application/json").header("If-Match", etag).body(described("guarded", "third"))
            .when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(412);
        // A weak or a bare tag names the same version.
        String third = given().contentType("application/json").header("If-Match", "W/" + next)
            .body(described("guarded", "third")).when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(200).extract().path("'@odata.etag'");
        given().contentType("application/json").header("If-Match", third.substring(1, third.length() - 1))
            .body(described("guarded", "fourth")).when().put(BASE + "/indexes('guarded')" + API)
            .then().statusCode(200);
    }

    @Test
    void deletingAnswers204ThenNotFoundAndHonoursItsConditions() {
        String etag = post(minimal("doomed")).then().statusCode(201).extract().path("'@odata.etag'");

        given().header("If-Match", "\"0xDEAD\"").when().delete(BASE + "/indexes('doomed')" + API)
            .then().statusCode(412);
        get("doomed").then().statusCode(200);
        given().header("If-Match", etag).when().delete(BASE + "/indexes('doomed')" + API)
            .then().statusCode(204);
        given().when().delete(BASE + "/indexes('doomed')" + API).then().statusCode(404)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo("No index with the name 'doomed' was found in a service named '"
                    + SERVICE + "'."))
            .body("error.details[0].code", equalTo("IndexNotFoundInService"));
        get("doomed").then().statusCode(404);
        // No missing index meets an If-Match, not even *: Azure answers 412 rather than 404.
        given().header("If-Match", "*").when().delete(BASE + "/indexes('doomed')" + API).then().statusCode(412);
        given().header("If-Match", etag).when().delete(BASE + "/indexes('doomed')" + API).then().statusCode(412);
    }

    @Test
    void definitionsOutsideTheRulesAreRefused() {
        String key = "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}";
        String[] refused = {
            // index names
            minimal("Upper"), minimal("-leading"), minimal("_leading"), minimal("double--dash"),
            minimal("double__underscore"), minimal("x"), minimal("x".repeat(129)), minimal("dot.ted"),
            "{\"fields\": [" + key + "]}",
            // fields
            "{\"name\": \"nofields\"}",
            withFields("nokey", "{\"name\": \"id\", \"type\": \"Edm.String\"}"),
            withFields("twokeys", key + ", {\"name\": \"other\", \"type\": \"Edm.String\", \"key\": true}"),
            withFields("intkey", "{\"name\": \"id\", \"type\": \"Edm.Int32\", \"key\": true}"),
            withFields("badname", key + ", {\"name\": \"1starts\", \"type\": \"Edm.String\"}"),
            withFields("badname2", key + ", {\"name\": \"has-dash\", \"type\": \"Edm.String\"}"),
            withFields("reserved", key + ", {\"name\": \"azureSearchScore\", \"type\": \"Edm.String\"}"),
            withFields("dupe", key + ", {\"name\": \"id\", \"type\": \"Edm.Int32\"}"),
            withFields("notype", key + ", {\"name\": \"x\"}"),
            withFields("badtype", key + ", {\"name\": \"x\", \"type\": \"Edm.Guid\"}"),
            withFields("nested", key + ", {\"name\": \"x\", \"type\": \"Collection(Collection(Edm.String))\"}"),
            // the vector element types are valid inside a collection only
            withFields("single", key + ", {\"name\": \"x\", \"type\": \"Edm.Single\"}"),
            // vector fields
            withFields("nodims", key + ", {\"name\": \"v\", \"type\": \"Collection(Edm.Single)\","
                    + " \"vectorSearchProfile\": \"p\"}"),
            withFields("dims1", key + ", {\"name\": \"v\", \"type\": \"Collection(Edm.Single)\", \"dimensions\": 1,"
                    + " \"vectorSearchProfile\": \"p\"}"),
            withFields("noprofile", key + ", {\"name\": \"v\", \"type\": \"Collection(Edm.Single)\","
                    + " \"dimensions\": 4}"),
            // complex fields
            withFields("emptycomplex", key + ", {\"name\": \"c\", \"type\": \"Edm.ComplexType\"}"),
            withFields("subkey", "{\"name\": \"c\", \"type\": \"Edm.ComplexType\", \"fields\": [" + key + "]}"),
            withFields("simplechildren", key + ", {\"name\": \"s\", \"type\": \"Edm.String\", \"fields\": ["
                    + "{\"name\": \"t\", \"type\": \"Edm.String\"}]}"),
            // a complex field has no attributes of its own
            withFields("complexflag", key + ", {\"name\": \"c\", \"type\": \"Edm.ComplexType\", \"searchable\": true,"
                    + " \"fields\": [{\"name\": \"t\", \"type\": \"Edm.String\"}]}"),
            withFields("complexanalyzer", key + ", {\"name\": \"c\", \"type\": \"Edm.ComplexType\","
                    + " \"analyzer\": \"en.lucene\", \"fields\": [{\"name\": \"t\", \"type\": \"Edm.String\"}]}"),
            withFields("complexsynonyms", key + ", {\"name\": \"c\", \"type\": \"Edm.ComplexType\","
                    + " \"synonymMaps\": [\"m\"], \"fields\": [{\"name\": \"t\", \"type\": \"Edm.String\"}]}"),
            // attributes the field's type rules out
            withFields("searchableint", key + ", {\"name\": \"n\", \"type\": \"Edm.Int32\", \"searchable\": true}"),
            withFields("sortablelist", key + ", {\"name\": \"t\", \"type\": \"Collection(Edm.String)\","
                    + " \"sortable\": true}"),
            withFields("sortableinlist", key + ", {\"name\": \"rooms\", \"type\": \"Collection(Edm.ComplexType)\","
                    + " \"fields\": [{\"name\": \"t\", \"type\": \"Edm.String\", \"sortable\": true}]}"),
            withFields("facetablepoint", key + ", {\"name\": \"g\", \"type\": \"Edm.GeographyPoint\","
                    + " \"facetable\": true}"),
            withVectorProfile("vectornotsearchable", vector(", \"searchable\": false")),
            withVectorProfile("vectorfilterable", vector(", \"filterable\": true")),
            withVectorProfile("vectorsortable", vector(", \"sortable\": true")),
            withVectorProfile("vectorfacetable", vector(", \"facetable\": true")),
            // retrievable and stored
            withFields("hiddenkey", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true, \"retrievable\": false}"),
            withFields("unstoredkey", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true, \"stored\": false}"),
            withFields("unstoredtext", key + ", {\"name\": \"t\", \"type\": \"Edm.String\", \"stored\": false}"),
            // the vectorSearch section
            withVectorSection("noalgorithm", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\": \"x\"}]"),
            withVectorSection("novectorizer", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\": \"a\","
                    + " \"vectorizer\": \"x\"}], \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\"}]"),
            withVectorSection("noparameters", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\": \"a\","
                    + " \"vectorizer\": \"z\"}], \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\"}],"
                    + " \"vectorizers\": [{\"name\": \"z\", \"kind\": \"customWebApi\"}]"),
            withVectorSection("hammingfloats", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\": \"a\"}],"
                    + " \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\", \"hnswParameters\": {\"metric\":"
                    + " \"hamming\"}}]"),
            withVectorProfile("unpackedbytes", "{\"name\": \"v\", \"type\": \"Collection(Edm.Byte)\", \"dimensions\": 16,"
                    + " \"vectorSearchProfile\": \"p\"}"),
        };
        for (String body : refused) {
            post(body).then().statusCode(400).body("error.code", equalTo("OperationNotAllowed"));
        }
        given().when().get(BASE + "/indexes" + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void aCustomVectorizersSecretsAreReadAsRedactedAndAnUpdateCanSendThemBack() {
        String index = withVectorSection("secret", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\":"
                + " \"a\", \"vectorizer\": \"z\"}], \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\"}],"
                + " \"vectorizers\": [{\"name\": \"z\", \"kind\": \"customWebApi\", \"customWebApiParameters\":"
                + " {\"uri\": \"https://fn.example/api/embed?code=secret\", \"httpHeaders\": {\"api-key\": \"k\"}}}]");
        post(index).then().statusCode(201)
            .body("vectorSearch.vectorizers[0].customWebApiParameters.uri",
                    equalTo("https://fn.example/api/embed?code=<redacted>"))
            .body("vectorSearch.vectorizers[0].customWebApiParameters.httpHeaders.'api-key'", equalTo("<redacted>"));
        // What a read answered, sent back, changes nothing: Azure answers no ETag then.
        String read = get("secret").then().statusCode(200).extract().asString();
        put("secret", read).then().statusCode(200).header("ETag", nullValue());
        put("secret", read.replace("https://fn.example", "https://other.example")).then().statusCode(400)
            .body("error.message", containsString("Send the actual secret value"));
        // A new index has no secret for a placeholder to keep, created by POST or by PUT.
        post(index.replace("\"secret\", \"fields\"", "\"fresh\", \"fields\"").replace("code=secret",
                "code=<redacted>")).then().statusCode(400)
            .body("error.message", containsString("Send the actual secret value"));
        // An algorithm with no kind is refused, not a crash.
        post(withVectorSection("nokind", vector(""), "\"profiles\": [{\"name\": \"p\", \"algorithm\": \"a\"}],"
                + " \"algorithms\": [{\"name\": \"a\"}]")).then().statusCode(400)
            .body("error.message", containsString("needs a 'kind' of hnsw, exhaustiveKnn"));
    }

    @Test
    void anUnknownProfileAndARetrievableUnstoredVectorAreRefusedAsRecorded() {
        String unknown = "The field 'v' uses a vector search algorithm configuration 'undeclared' which is not defined.";
        post(withFields("unknownprofile", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}, {\"name\":"
                + " \"v\", \"type\": \"Collection(Edm.Single)\", \"dimensions\": 4, \"vectorSearchProfile\":"
                + " \"undeclared\"}")).then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.message", equalTo("The request is invalid. Details: definition : " + unknown))
            .body("error.details[0].code", equalTo("UnknownVectorAlgorithmConfiguration"))
            .body("error.details[0].message", equalTo(unknown + " Parameters: definition"));
        post(withVectorProfile("unstoredretrievable", vector(", \"stored\": false, \"retrievable\": true")))
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestParameter"))
            .body("error.message", equalTo("The request is invalid. Details: definition : The field 'v' is marked as"
                    + " not stored but is marked as retrievable. A retrievable field must be stored. Either set"
                    + " 'stored=false' and 'retrievable=false' or 'stored=true'."))
            .body("error.details[0].code", equalTo("InvalidField"));
    }

    @Test
    void binaryVectorsArePackedBytesComparedByHamming() {
        post(withVectorSection("binary", "{\"name\": \"v\", \"type\": \"Collection(Edm.Byte)\", \"dimensions\": 16,"
                + " \"vectorEncoding\": \"packedBit\", \"vectorSearchProfile\": \"p\"}", "\"profiles\": [{\"name\":"
                + " \"p\", \"algorithm\": \"a\"}], \"algorithms\": [{\"name\": \"a\", \"kind\": \"exhaustiveKnn\","
                + " \"exhaustiveKnnParameters\": {\"metric\": \"hamming\"}}]")).then().statusCode(201)
            .body("fields[1].vectorEncoding", equalTo("packedBit"));
    }

    @Test
    void valuesOfTheWrongJsonTypeAreRefusedRatherThanDefaulted() {
        String key = "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}";
        String[] refused = {
            "{\"name\": 7, \"fields\": [" + key + "]}",
            "{\"name\": \"xx\", \"fields\": \"id\"}",
            "{\"name\": \"xx\", \"fields\": [\"id\"]}",
            "{\"name\": \"xx\", \"fields\": [" + key + "], \"scoringProfiles\": {}}",
            "{\"name\": \"xx\", \"fields\": [" + key + "], \"vectorSearch\": []}",
            "{\"name\": \"xx\", \"fields\": [" + key + "], \"description\": 5}",
            withFields("xx", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": \"yes\"}"),
            withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"searchable\": 1}"),
            withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"analyzer\": 5}"),
            withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"fields\": \"none\"}"),
            withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"synonymMaps\": \"map\"}"),
            withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"synonymMaps\": [3, {\"x\": 1}]}"),
            "[]",
            "null",
            "{not json",
        };
        for (String body : refused) {
            // Azure refuses what its reader cannot read with no code.
            post(body).then().statusCode(400).body("error.code", equalTo(""));
        }
        post(withFields("xx", key + ", {\"name\": \"f\", \"type\": \"Edm.String\", \"synonymMaps\": [3]}"))
            .then().statusCode(400)
            .body("error.message", equalTo("The request is invalid. Details: Cannot convert the literal '3' to the"
                    + " expected type 'Edm.String'."));
        post("null").then().statusCode(400)
            .body("error.message", equalTo("The request is invalid. Details: An unexpected 'PrimitiveValue' node"
                    + " was found when reading from the JSON reader. A 'StartObject' node was expected."));
    }

    @Test
    void aBooleanWrittenAsAStringIsReadAsAzureReadsIt() {
        post(withFields("strings", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": \"true\"},"
                + " {\"name\": \"f\", \"type\": \"Edm.String\", \"searchable\": \"false\"}"))
            .then().statusCode(201)
            .body("fields[0].key", equalTo(true))
            .body("fields[1].searchable", equalTo(false));
    }

    @Test
    void aRefusedUpdateLeavesTheDefinitionAndItsEtagAsTheyWere() {
        String etag = post(minimal("kept")).then().statusCode(201).extract().path("'@odata.etag'");

        put("kept", withFields("kept", "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true,"
                + " \"synonymMaps\": [3]}"))
            .then().statusCode(400);
        put("kept", "null").then().statusCode(400).body("error.code", equalTo(""));
        put("kept", minimal("other")).then().statusCode(400)
            .body("error.code", equalTo("400"))
            .body("error.message", equalTo("The index name 'other' in the request payload does not match the name"
                    + " 'kept' in the request URL."));

        get("kept").then().statusCode(200)
            .body("'@odata.etag'", equalTo(etag))
            .body("fields[0].synonymMaps", empty());
    }

    @Test
    void aVectorFieldIsRetrievableOnlyWhenItSaysSo() {
        post(withVectorProfile("vectors", vector("") + ", " + vector(", \"retrievable\": true").replace("\"v\"", "\"w\"")
                + ", " + vector(", \"retrievable\": false").replace("\"v\"", "\"x\"")))
            .then().statusCode(201)
            .body("fields[1].retrievable", equalTo(false))
            .body("fields[2].retrievable", equalTo(true))
            .body("fields[3].retrievable", equalTo(false));
    }

    @Test
    void addingAnAnalysisComponentToAnIndexNeedsAllowIndexDowntime() {
        String index = "{\"name\": \"analysed\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\","
                + " \"key\": true}%s]%s}";
        String analyzer = ", \"analyzers\": [{\"@odata.type\": \"#Microsoft.Azure.Search.CustomAnalyzer\","
                + " \"name\": \"mine\", \"tokenizer\": \"standard_v2\"}]";
        post(index.formatted("", "")).then().statusCode(201);
        String path = BASE + "/indexes('analysed')" + API;

        // An ordinary new field needs no downtime.
        put("analysed", index.formatted(", {\"name\": \"title\", \"type\": \"Edm.String\"}", ""))
            .then().statusCode(200);
        String withAnalyzer = index.formatted(", {\"name\": \"title\", \"type\": \"Edm.String\"}", analyzer);
        put("analysed", withAnalyzer).then().statusCode(400)
            .body("error.code", equalTo(""))
            .body("error.message", startsWith("An index with the name 'analysed' in service '" + SERVICE
                    + "' could not be updated. Index update not allowed because it would cause downtime."))
            .body("error.message", containsString("set the 'allowIndexDowntime' query parameter to 'true'"));
        given().contentType("application/json").body(withAnalyzer)
            .when().put(path + "&allowIndexDowntime=false").then().statusCode(400);
        given().contentType("application/json").body(withAnalyzer)
            .when().put(path + "&allowIndexDowntime=true").then().statusCode(200)
            .body("analyzers.name", contains("mine"));
        // Sending the analyzers the index already has needs no downtime either.
        put("analysed", withAnalyzer).then().statusCode(200);
    }

    @Test
    void anIndexOfTheSameServiceNameInAnotherCloudIsSeparate() {
        given().contentType("application/json").body("{\"location\": \"westus\", \"sku\": {\"name\": \"basic\"}}")
            .when().put(ARM_SERVICE + ARM_API).then().statusCode(201);
        post(minimal("shared")).then().statusCode(201);
        String governmentHost = SERVICE + ".search.azure.us";
        given().header("Host", governmentHost).when().get("/indexes('shared')" + API).then().statusCode(404);
        given().header("Host", governmentHost).contentType("application/json").body(minimal("shared"))
            .when().post("/indexes" + API).then().statusCode(201);

        given().when().delete(ARM_SERVICE + ARM_API).then().statusCode(200);

        get("shared").then().statusCode(404);
        given().header("Host", governmentHost).when().get("/indexes('shared')" + API).then().statusCode(200);
    }

    @Test
    void multiValuedFieldsAreNotSortableAndAnUnstoredVectorIsNotRetrievable() {
        post(withVectorProfile("multi", "{\"name\": \"rooms\", \"type\": \"Collection(Edm.ComplexType)\","
                + " \"fields\": [{\"name\": \"kind\", \"type\": \"Edm.String\"},"
                + " {\"name\": \"bed\", \"type\": \"Edm.ComplexType\", \"fields\": ["
                + "{\"name\": \"size\", \"type\": \"Edm.Int32\"}]}]}, "
                + "{\"name\": \"home\", \"type\": \"Edm.ComplexType\", \"fields\": ["
                + "{\"name\": \"city\", \"type\": \"Edm.String\"}]}, "
                + vector(", \"stored\": false")))
            .then().statusCode(201)
            // Every simple field under a complex collection is multi-valued, however deep.
            .body("fields[1].fields[0].sortable", equalTo(false))
            .body("fields[1].fields[1].fields[0].sortable", equalTo(false))
            // Under a single complex field it is not.
            .body("fields[2].fields[0].sortable", equalTo(true))
            // stored false requires retrievable false, so that is its default.
            .body("fields[3].stored", equalTo(false))
            .body("fields[3].retrievable", equalTo(false));
    }

    @Test
    void anUpdateKeepsTheSimilarityAndEncryptionKeyItLeavesOutAndChangesTheSimilarityOnlyWithDowntime() {
        String encryptionKey = "\"encryptionKey\": {\"keyVaultKeyName\": \"k\", \"keyVaultKeyVersion\": \"%s\","
                + " \"keyVaultUri\": \"https://kv.vault.azure.net\"}";
        String similarity = "\"similarity\": {\"@odata.type\": \"#Microsoft.Azure.Search.BM25Similarity\","
                + " \"k1\": %s, \"b\": 0.5}";
        String index = "{\"name\": \"tuned\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}]%s}";
        put("tuned", index.formatted(", " + similarity.formatted("1.5") + ", " + encryptionKey.formatted("1")))
            .then().statusCode(201);

        // Leaving both out keeps them, as does an explicit null for the key.
        put("tuned", index.formatted("")).then().statusCode(200)
            .body("similarity.k1", equalTo(1.5f))
            .body("encryptionKey.keyVaultKeyVersion", equalTo("1"));
        put("tuned", index.formatted(", \"encryptionKey\": null")).then().statusCode(200)
            .body("encryptionKey.keyVaultKeyVersion", equalTo("1"));
        // The same similarity passes, and the key may be rotated.
        put("tuned", index.formatted(", " + similarity.formatted("1.50") + ", " + encryptionKey.formatted("2")))
            .then().statusCode(200)
            .body("encryptionKey.keyVaultKeyVersion", equalTo("2"));

        // Its parameters change only with allowIndexDowntime=true, as on Azure; its algorithm never does.
        put("tuned", index.formatted(", " + similarity.formatted("1.8"))).then().statusCode(400)
            .body("error.code", equalTo(""))
            .body("error.message", containsString("or modify its similarity settings"));
        get("tuned").then().body("similarity.k1", equalTo(1.5f));
        given().contentType("application/json").body(index.formatted(", " + similarity.formatted("1.8")))
            .when().put(BASE + "/indexes('tuned')" + API + "&allowIndexDowntime=true").then().statusCode(200)
            .body("similarity.k1", equalTo(1.8f));
        given().contentType("application/json").body(index.formatted(", \"similarity\": {\"@odata.type\":"
                + " \"#Microsoft.Azure.Search.ClassicSimilarity\"}"))
            .when().put(BASE + "/indexes('tuned')" + API + "&allowIndexDowntime=true").then().statusCode(400)
            .body("error.code", equalTo(""))
            .body("error.message", equalTo("Similarity type cannot be changed on existing indexes."));
        get("tuned").then().body("similarity.k1", equalTo(1.8f));
    }

    @Test
    void aFieldAddedByAnUpdateCannotBeUnstored() {
        post(withVectorProfile("later", vector(""))).then().statusCode(201);

        put("later", withVectorProfile("later", vector("") + ", {\"name\": \"w\","
                + " \"type\": \"Collection(Edm.Single)\", \"dimensions\": 4, \"vectorSearchProfile\": \"p\","
                + " \"stored\": false}"))
            .then().statusCode(400)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", containsString("'w'"));
        get("later").then().body("fields.name", contains("id", "v"));
    }

    @Test
    void indexNamesAtTheEdgesOfTheNamingRulesAreAccepted() {
        for (String name : new String[] {"ab", "under_score", "trailing-", "a-b_c", "x".repeat(128)}) {
            post(minimal(name)).then().statusCode(201).body("name", equalTo(name));
        }
    }

    @Test
    void aPutsBodyMustNameTheIndexOfItsUrl() {
        put("nameless", "{\"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}]}")
            .then().statusCode(400)
            .body("error.message", equalTo("The request is invalid. Details: The index needs a 'name'."));
        // Index names are lowercase, and the body's must be the URL's exactly.
        put("Hotels", minimal("hotels")).then().statusCode(400)
            .body("error.message", containsString("'Hotels'"));
    }

    /** The index {@code grow} with the fields given and two vector search profiles, {@code p} and {@code p2}. */
    private static String grow(String fields) {
        return "{\"name\": \"grow\", \"fields\": [" + fields + "], \"vectorSearch\": {\"profiles\": ["
                + "{\"name\": \"p\", \"algorithm\": \"a\"}, {\"name\": \"p2\", \"algorithm\": \"a\"}],"
                + " \"algorithms\": [{\"name\": \"a\", \"kind\": \"hnsw\"}]}}";
    }

    @Test
    void anUpdateMayAddFieldsButNotChangeOrRemoveThem() {
        String id = "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}";
        String vector = "{\"name\": \"v\", \"type\": \"Collection(Edm.Single)\", \"dimensions\": 4,"
                + " \"vectorSearchProfile\": \"%s\"}";
        String key = id + ", " + vector.formatted("p");
        String address = "{\"name\": \"address\", \"type\": \"Edm.ComplexType\", \"fields\": ["
                + "{\"name\": \"city\", \"type\": \"Edm.String\"}%s]}";
        String title = "{\"name\": \"title\", \"type\": \"Edm.String\"%s}";
        put("grow", grow(key + ", " + title.formatted("") + ", " + address.formatted("")))
            .then().statusCode(201);

        // A new field, a new sub-field, and an attribute that does not decide how a field is indexed.
        put("grow", grow(key + ", " + title.formatted(", \"retrievable\": false") + ", "
                + address.formatted(", {\"name\": \"street\", \"type\": \"Edm.String\"}")
                + ", {\"name\": \"rating\", \"type\": \"Edm.Int32\"}"))
            .then().statusCode(200)
            .body("fields.name", contains("id", "v", "title", "address", "rating"))
            .body("fields[2].retrievable", equalTo(false))
            .body("fields[3].fields.name", contains("city", "street"));

        String street = address.formatted(", {\"name\": \"street\", \"type\": \"Edm.String\"}");
        String rating = ", {\"name\": \"rating\", \"type\": \"Edm.Int32\"}";
        String[] refused = {
            // removed
            grow(key + ", " + title.formatted("") + ", " + street),
            // another type
            grow(key + ", {\"name\": \"title\", \"type\": \"Edm.Int32\"}, " + street + rating),
            // another attribute
            grow(key + ", " + title.formatted(", \"searchable\": false") + ", " + street + rating),
            grow(key + ", " + title.formatted(", \"analyzer\": \"en.lucene\"") + ", " + street + rating),
            // a sub-field removed
            grow(key + ", " + title.formatted("") + ", " + address.formatted("") + rating),
            // another vector search profile
            grow(id + ", " + vector.formatted("p2") + ", " + title.formatted("") + ", " + street + rating),
        };
        for (String body : refused) {
            put("grow", body).then().statusCode(400)
                .body("error.code", equalTo("OperationNotAllowed"))
                .body("error.message", matchesPattern("Existing field(\\(s\\))? '.+' cannot be (deleted|changed)\\."))
                .body("error.details[0].code", matchesPattern("Cannot(Delete|Change)ExistingField"));
        }
        // Azure's words, recorded.
        put("grow", refused[0]).then().body("error.message", equalTo("Existing field(s) 'rating' cannot be deleted."));
        put("grow", refused[1]).then().body("error.message", equalTo("Existing field 'title' cannot be changed."));
        put("grow", refused[5]).then().body("error.message", equalTo("Existing field 'v' cannot be changed."));
        get("grow").then().statusCode(200)
            .body("fields[1].vectorSearchProfile", equalTo("p"))
            .body("fields[2].retrievable", equalTo(false));
    }

    @Test
    void theStatisticsOfAnIndexAndOfTheServiceHaveTheSpecsShape() {
        post(minimal("counted")).then().statusCode(201);

        given().when().get(BASE + "/indexes('counted')/search.stats" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE
                    + "/$metadata#Microsoft.Azure.Search.V2025_09_01.IndexStatistics"))
            .body("documentCount", equalTo(0))
            .body("storageSize", equalTo(0))
            .body("vectorIndexSize", equalTo(0));
        given().when().get(BASE + "/indexes('missing')/search.stats" + API).then().statusCode(404);

        // A service ARM never declared reports as a standard one.
        given().when().get(BASE + "/servicestats" + API).then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE
                    + "/$metadata#Microsoft.Azure.Search.V2025_09_01.ServiceStatistics"))
            .body("counters.keySet()", contains("documentCount", "indexesCount", "indexersCount",
                    "dataSourcesCount", "storageSize", "synonymMaps", "skillsetCount", "vectorIndexSize"))
            .body("counters.indexesCount.usage", equalTo(1))
            .body("counters.indexesCount.quota", equalTo(50))
            .body("counters.documentCount.usage", equalTo(0))
            .body("counters.documentCount.quota", nullValue())
            .body("counters", hasKey("indexersCount"))
            .body("counters", hasKey("dataSourcesCount"))
            .body("counters", hasKey("storageSize"))
            .body("counters", hasKey("synonymMaps"))
            .body("counters", hasKey("skillsetCount"))
            .body("counters", hasKey("vectorIndexSize"))
            .body("limits.maxFieldsPerIndex", equalTo(1000))
            .body("limits.maxFieldNestingDepthPerIndex", equalTo(10))
            .body("limits.maxComplexCollectionFieldsPerIndex", equalTo(40))
            .body("limits.maxComplexObjectsInCollectionsPerDocument", equalTo(3000));
    }

    @Test
    void theServiceCountersAreThoseOfTheApiVersion() {
        // aliasesCount is in the previews from 2021-04-30 and stable from 2026-04-01; the knowledge counters
        // from 2026-05-01-preview, and in a stable version newer than any in the specs.
        given().when().get(BASE + "/servicestats?api-version=2026-04-01").then().statusCode(200)
            .body("counters", hasKey("aliasesCount"))
            .body("counters", not(hasKey("knowledgeBasesCount")))
            .body("'@odata.context'", endsWith("Microsoft.Azure.Search.V2026_04_01.ServiceStatistics"));
        given().when().get(BASE + "/servicestats?api-version=2025-11-01-preview").then().statusCode(200)
            .body("counters", hasKey("aliasesCount"))
            .body("counters", not(hasKey("knowledgeSourcesCount")))
            .body("'@odata.context'", endsWith("Microsoft.Azure.Search.V2025_11_01_Preview.ServiceStatistics"));
        given().when().get(BASE + "/servicestats?api-version=2026-05-01-preview").then().statusCode(200)
            .body("counters", hasKey("knowledgeBasesCount"))
            .body("counters", hasKey("knowledgeSourcesCount"));
        given().when().get(BASE + "/servicestats?api-version=2026-10-01").then().statusCode(200)
            .body("counters", hasKey("aliasesCount"))
            .body("counters", hasKey("knowledgeBasesCount"));
    }

    /** Creates the ARM service with {@code sku} and {@code properties}, then checks its statistics. */
    private static void quotas(String sku, String properties, Map<String, Matcher<?>> expected) {
        given().when().delete(ARM_SERVICE + ARM_API);
        given().contentType("application/json").body("{\"location\": \"westus\", \"sku\": {\"name\": \"" + sku
                + "\"}, \"properties\": {" + properties + "}}")
            .when().put(ARM_SERVICE + ARM_API).then().statusCode(201);
        ValidatableResponse stats = given().when().get(BASE + "/servicestats" + API).then().statusCode(200);
        expected.forEach(stats::body);
    }

    @Test
    void theQuotasFollowTheServicesSkuPartitionsAndHostingMode() {
        long gb = 1024L * 1024 * 1024;
        // A free service reports the quotas of a real one.
        quotas("free", "", Map.of(
                "counters.indexesCount.quota", equalTo(3),
                "counters.indexersCount.quota", equalTo(3),
                "counters.dataSourcesCount.quota", equalTo(3),
                "counters.synonymMaps.quota", equalTo(3),
                "counters.skillsetCount.quota", equalTo(3),
                "counters.storageSize.quota", equalTo(52428800),
                "counters.documentCount.quota", nullValue(),
                "counters.vectorIndexSize.quota", nullValue(),
                "limits.maxStoragePerIndex", equalTo(52428800)));
        quotas("basic", "", Map.of(
                "counters.indexesCount.usage", equalTo(0),
                "counters.indexesCount.quota", equalTo(15)));
        // Three S1 partitions: 3 x 160 GB of storage and 3 x 35 GB of vectors, each index able to take it all.
        quotas("standard", "\"partitionCount\": 3", Map.of(
                "counters.storageSize.quota", equalTo(3 * 160 * gb),
                "counters.vectorIndexSize.quota", equalTo(3 * 35 * gb),
                "counters.indexersCount.quota", equalTo(50),
                "counters.synonymMaps.quota", equalTo(5),
                "limits.maxStoragePerIndex", equalTo(3 * 160 * gb)));
        // S2 caps an index at 1.88 TB, under the 12 x 512 GB of the service.
        quotas("standard2", "\"partitionCount\": 12", Map.of(
                "counters.storageSize.quota", equalTo(12 * 512 * gb),
                "limits.maxStoragePerIndex", equalTo(Math.round(1.88 * 1024 * gb))));
        // A high-density S3 service: 1000 of each object per partition, and indexes of at most 100 GB.
        quotas("standard3", "\"hostingMode\": \"highDensity\", \"partitionCount\": 2", Map.of(
                "counters.indexesCount.quota", equalTo(2000),
                "counters.indexersCount.quota", equalTo(2000),
                "counters.synonymMaps.quota", equalTo(20),
                "limits.maxStoragePerIndex", equalTo(100 * gb)));
    }

    @Test
    void aRequestWithoutAnApiVersionIsRefused() {
        given().when().get(BASE + "/indexes").then().statusCode(400)
            .body("error.code", equalTo("MissingRequiredParameter"))
            .body("error.message", containsString("api-version"));
    }

    @Test
    void whatIsNotServedYetAnswersNotFound() {
        post(minimal("later")).then().statusCode(201);

        given().when().get(BASE + "/knowledgebases" + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
        given().when().patch(BASE + "/indexes('later')" + API).then().statusCode(405);
        given().when().get(BASE + "/servicestats/x" + API).then().statusCode(404);
        given().when().get(BASE + "/servicestats('x')" + API).then().statusCode(404);
        given().when().post(BASE + "/servicestats" + API).then().statusCode(405);
    }

    private static String withComponent(String section, String component) {
        return "{\"name\": \"opts\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true}],"
                + " \"" + section + "\": [" + component + "]}";
    }

    @Test
    void aComponentOptionLuceneWouldRefuseIsRefusedWhenTheIndexIsDefined() {
        // Solr refusing one would leave the index unsearchable, so the definition is refused instead.
        post(withComponent("tokenizers", "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternTokenizer\","
                + " \"name\": \"bad\", \"pattern\": \"([a-z\"}")).then().statusCode(400)
            .body("error.code", equalTo(""))
            .body("error.message", containsString("The PatternTokenizer 'bad' is invalid: the pattern '([a-z'"));
        post(withComponent("tokenFilters", "{\"@odata.type\": \"#Microsoft.Azure.Search.NGramTokenFilterV2\","
                + " \"name\": \"grams\", \"minGram\": 3, \"maxGram\": 2}")).then().statusCode(400)
            .body("error.message", containsString("'minGram' (3) cannot be greater than 'maxGram' (2)"));
        post(withComponent("tokenFilters", "{\"@odata.type\": \"#Microsoft.Azure.Search.ShingleTokenFilter\","
                + " \"name\": \"sh\", \"minShingleSize\": 1}")).then().statusCode(400);
        // A normalizer's char filter is checked the same way.
        post(withComponent("charFilters", "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternReplaceCharFilter\","
                + " \"name\": \"pr\", \"pattern\": \"(\", \"replacement\": \"\"}")).then().statusCode(400);
        post(withComponent("tokenFilters", "{\"@odata.type\": \"#Microsoft.Azure.Search.NGramTokenFilterV2\","
                + " \"name\": \"grams\", \"minGram\": 2, \"maxGram\": 3}")).then().statusCode(201);
    }

    /** A component Solr would refuse, and what the refusal says. */
    private static final List<List<String>> REFUSED_COMPONENTS = List.of(
            List.of("tokenizers", "PatternTokenizer", "\"flags\": 3", "'flags' must be a string"),
            List.of("tokenizers", "PatternTokenizer", "\"pattern\": \"(a)\", \"group\": 2",
                    "'group' must be -1 or a group of the pattern (0 to 1)"),
            List.of("tokenizers", "NGramTokenizer", "\"minGram\": 1, \"maxGram\": 100000",
                    "'maxGram' must be from 1 to 300"),
            List.of("tokenizers", "StandardTokenizerV2", "\"maxTokenLength\": 0", "'maxTokenLength' must be from 1"),
            List.of("tokenizers", "PathHierarchyTokenizerV2", "\"delimiter\": \"ab\"",
                    "'delimiter' must be one character"),
            List.of("tokenizers", "PathHierarchyTokenizerV2", "\"skip\": -1", "'skip' cannot be negative"),
            List.of("tokenFilters", "ShingleTokenFilter", "\"maxShingleSize\": 1000", "'maxShingleSize' must be"),
            List.of("tokenFilters", "PatternReplaceTokenFilter", "\"pattern\": \"a\", \"replacement\": \"$9\"",
                    "names group 9, and the pattern has 0"),
            List.of("tokenFilters", "PatternReplaceTokenFilter", "\"pattern\": \"a\", \"replacement\": \"b\\\\\"",
                    "ends with a backslash"),
            List.of("tokenFilters", "PatternReplaceTokenFilter", "\"replacement\": \"b\"", "'pattern' is required"),
            List.of("tokenFilters", "DictionaryDecompounderTokenFilter", "\"wordList\": []", "'wordList' needs"),
            List.of("tokenFilters", "SynonymTokenFilter", "\"synonyms\": [\"a => b => c\"]",
                    "Only one explicit mapping"),
            List.of("tokenFilters", "StopwordsTokenFilter", "\"stopwords\": [\"a\\nb\"]", "cannot span lines"),
            List.of("tokenFilters", "KeepTokenFilter", "\"keepWords\": \"a\"", "'keepWords' must be a list"),
            List.of("charFilters", "MappingCharFilter", "\"mappings\": [\"=>x\"]", "maps nothing"),
            List.of("charFilters", "MappingCharFilter", "\"mappings\": [\"a=>b\", \"a=>c\"]", "'a' is mapped twice"));

    @Test
    void everyOptionSolrWouldRefuseIsRefusedWithItsReason() {
        for (List<String> refused : REFUSED_COMPONENTS) {
            post(withComponent(refused.get(0), "{\"@odata.type\": \"#Microsoft.Azure.Search." + refused.get(1)
                    + "\", \"name\": \"bad\", " + refused.get(2) + "}")).then().statusCode(400)
                .body("error.message", containsString(refused.get(3)));
        }
        // Their valid counterparts are taken.
        post(withComponent("tokenFilters", "{\"@odata.type\": \"#Microsoft.Azure.Search.PatternReplaceTokenFilter\","
                + " \"name\": \"ok\", \"pattern\": \"(a)(?<rest>b)\", \"replacement\": \"$1${rest}\\\\$\"}"))
            .then().statusCode(201);
    }

    // ── Suggesters ───────────────────────────────────────────────────────────

    /** An index with a key, searchable strings, and the suggesters given. */
    private static String withSuggesters(String suggesters) {
        return "{\"name\": \"sugg\", \"fields\": [{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true},"
                + " {\"name\": \"name\", \"type\": \"Edm.String\"},"
                + " {\"name\": \"french\", \"type\": \"Edm.String\", \"analyzer\": \"fr.microsoft\"},"
                + " {\"name\": \"code\", \"type\": \"Edm.String\", \"searchable\": false},"
                + " {\"name\": \"tags\", \"type\": \"Collection(Edm.String)\"},"
                + " {\"name\": \"exact\", \"type\": \"Edm.String\", \"analyzer\": \"keyword\"},"
                + " {\"name\": \"custom\", \"type\": \"Edm.String\", \"analyzer\": \"mine\"},"
                + " {\"name\": \"address\", \"type\": \"Edm.ComplexType\", \"fields\": ["
                + "{\"name\": \"city\", \"type\": \"Edm.String\"}]}],"
                + " \"analyzers\": [{\"@odata.type\": \"#Microsoft.Azure.Search.CustomAnalyzer\", \"name\": \"mine\","
                + " \"tokenizer\": \"whitespace\"}],"
                + " \"suggesters\": [" + suggesters + "]}";
    }

    private static String suggester(String name, String sourceFields) {
        return "{\"name\": \"" + name + "\", \"searchMode\": \"analyzingInfixMatching\", \"sourceFields\": ["
                + sourceFields + "]}";
    }

    @Test
    void aSuggesterMayNameSearchableStringsReadByTheStandardOrALanguageAnalyzer() {
        post(withSuggesters(suggester("sg", "\"name\", \"french\", \"address/city\""))).then().statusCode(201)
            .body("suggesters[0].name", equalTo("sg"))
            .body("suggesters[0].searchMode", equalTo("analyzingInfixMatching"))
            .body("suggesters[0].sourceFields", contains("name", "french", "address/city"));
    }

    @Test
    void aSuggesterBreakingLearnsRulesIsRefused() {
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put(suggester("a", "\"name\"") + ", " + suggester("b", "\"french\""), "only one suggester");
        refused.put("{\"searchMode\": \"analyzingInfixMatching\", \"sourceFields\": [\"name\"]}", "needs a 'name'");
        refused.put("{\"name\": \"sg\", \"sourceFields\": [\"name\"]}", "needs a 'searchMode'");
        refused.put("{\"name\": \"sg\", \"searchMode\": \"prefix\", \"sourceFields\": [\"name\"]}",
                "Requested value 'prefix' was not found.");
        refused.put(suggester("sg", ""), "needs 'sourceFields'");
        refused.put(suggester("sg", "\"nosuch\""), "which the index does not have");
        refused.put(suggester("sg", "\"code\""), "must be a searchable field of type Edm.String");
        refused.put(suggester("sg", "\"tags\""), "must be a searchable field of type Edm.String");
        refused.put(suggester("sg", "\"exact\""), "uses the analyzer 'keyword'");
        refused.put(suggester("sg", "\"custom\""), "uses the analyzer 'mine'");
        refused.put(suggester("sg", "3"), "Cannot convert the literal '3'");
        for (Map.Entry<String, String> entry : refused.entrySet()) {
            String message = post(withSuggesters(entry.getKey())).then().statusCode(400)
                .extract().jsonPath().getString("error.message");
            assertThat(entry.getKey(), message, containsString(entry.getValue()));
        }
    }

    @Test
    void aNewSuggesterOnAFieldTheIndexAlreadyHadIsRefusedAsRecorded() {
        String fields = "{\"name\": \"id\", \"type\": \"Edm.String\", \"key\": true},"
                + " {\"name\": \"name\", \"type\": \"Edm.String\"}, {\"name\": \"category\", \"type\": \"Edm.String\"}";
        post("{\"name\": \"grown\", \"fields\": [" + fields + "], \"suggesters\": ["
                + suggester("fancy", "\"name\"") + "]}").then().statusCode(201);

        String message = "Fields that were already present in an index (category) cannot be referenced by a new"
                + " suggester. Only new fields added in the same index update operation are allowed.";
        put("grown", "{\"name\": \"grown\", \"fields\": [" + fields + "], \"suggesters\": ["
                + suggester("suggestion", "\"category\"") + "]}").then().statusCode(400)
            .body("error.code", equalTo("OperationNotAllowed"))
            .body("error.message", equalTo(message))
            .body("error.details[0].code", equalTo("InvalidSuggesterUpdate"))
            .body("error.details[0].message", equalTo(message));
        // Nor can the suggester that exists take it on.
        put("grown", "{\"name\": \"grown\", \"fields\": [" + fields + "], \"suggesters\": ["
                + suggester("fancy", "\"name\", \"category\"") + "]}").then().statusCode(400)
            .body("error.details[0].code", equalTo("InvalidSuggesterUpdate"));
        // A field added in the same update can be named, and the suggester that exists kept.
        put("grown", "{\"name\": \"grown\", \"fields\": [" + fields + ", {\"name\": \"notes\", \"type\":"
                + " \"Edm.String\"}], \"suggesters\": [" + suggester("fancy", "\"name\", \"notes\"") + "]}")
            .then().statusCode(200).body("suggesters[0].sourceFields", contains("name", "notes"));
    }
}

