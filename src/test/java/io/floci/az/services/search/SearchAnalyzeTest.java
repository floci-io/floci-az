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
import static org.hamcrest.Matchers.hasSize;

/**
 * {@code search.analyze} without the Solr sidecar: the normalizers, answered in Java as the SDK test recordings show
 * (java {@code CustomAnalyzerTests}), and the requests refused before any analysis runs. The analyzers and tokenizers
 * Solr runs are checked by {@code SearchSolrDockerTest}.
 */
@QuarkusTest
@DisplayName("Azure AI Search: analyze")
class SearchAnalyzeTest {

    private static final String SERVICE = "analyzesvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2025-09-01";

    @BeforeEach
    void anIndex() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("""
                {"name": "words", "fields": [{"name": "id", "type": "Edm.String", "key": true}],
                 "normalizers": [{"@odata.type": "#Microsoft.Azure.Search.CustomNormalizer", "name": "tidy",
                   "tokenFilters": ["asciifolding", "uppercase"]}]}""")
            .when().post(BASE + "/indexes" + API).then().statusCode(201);
    }

    private static Response analyze(String body) {
        return given().contentType("application/json").body(body)
            .when().post(BASE + "/indexes('words')/search.analyze" + API);
    }

    @Test
    void aNormalizerAnswersTheWholeTextAsOneTokenAsTheRecordingsShow() {
        analyze("{\"text\": \"One two\", \"normalizer\": \"lowercase\"}").then().statusCode(200)
            .body("'@odata.context'", endsWith(BASE + "/$metadata#Microsoft.Azure.Search.V2025_09_01.AnalyzeResult"))
            .body("tokens", hasSize(1))
            .body("tokens[0].token", equalTo("one two"))
            .body("tokens[0].startOffset", equalTo(0))
            .body("tokens[0].endOffset", equalTo(7))
            .body("tokens[0].position", equalTo(0));
        String text = "Item ① in my ⑽ point rant is that 75０℉ is uncomfortably warm.";
        analyze("{\"text\": \"" + text + "\", \"normalizer\": \"asciifolding\"}").then().statusCode(200)
            .body("tokens.token", contains("Item 1 in my (10) point rant is that 750F is uncomfortably warm."))
            .body("tokens[0].endOffset", equalTo(text.length()));
        analyze("{\"text\": \"crème\", \"normalizer\": \"tidy\"}").then().statusCode(200)
            .body("tokens.token", contains("CREME"));
    }

    @Test
    void aRequestNeedsATextAndExactlyOneOfAnalyzerTokenizerAndNormalizer() {
        analyze("{\"analyzer\": \"keyword\"}").then().statusCode(400)
            .body("error.code", equalTo(""))
            .body("error.message", containsString("'text'"));
        analyze("{\"text\": \"x\"}").then().statusCode(400)
            .body("error.message", containsString("exactly one"));
        analyze("{\"text\": \"x\", \"analyzer\": \"keyword\", \"tokenizer\": \"whitespace\"}").then().statusCode(400);
        analyze("{\"text\": \"x\", \"analyzer\": \"keyword\", \"tokenFilters\": [\"lowercase\"]}").then()
            .statusCode(400);
        analyze("{\"text\": \"\u00c9COLE\", \"normalizer\": \"lowercase\", \"tokenFilters\": [\"asciifolding\"]}")
            .then().statusCode(400).body("error.message", containsString("with a 'tokenizer'"));
        analyze("{\"text\": \"x\", \"normalizer\": \"lowercase\", \"charFilters\": [\"html_strip\"]}").then()
            .statusCode(400);
        analyze("{\"text\": \"x\", \"tokenizer\": \"whitespace\", \"tokenFilters\": \"lowercase\"}").then()
            .statusCode(400).body("error.message", containsString("'tokenFilters'"));
    }

    @Test
    void aNameTheIndexDoesNotKnowIsRefused() {
        analyze("{\"text\": \"x\", \"normalizer\": \"nosuch\"}").then().statusCode(400)
            .body("error.message", containsString("'nosuch'"));
        analyze("{\"text\": \"x\", \"analyzer\": \"nosuch\"}").then().statusCode(400);
        analyze("{\"text\": \"x\", \"tokenizer\": \"nosuch\"}").then().statusCode(400);
        analyze("{\"text\": \"x\", \"tokenizer\": \"whitespace\", \"charFilters\": [\"nosuch\"]}").then()
            .statusCode(400);
    }

    @Test
    void anIndexTheServiceDoesNotHaveIsNotFound() {
        given().contentType("application/json").body("{\"text\": \"x\", \"normalizer\": \"lowercase\"}")
            .when().post(BASE + "/indexes('nosuch')/search.analyze" + API).then().statusCode(404);
    }

    @Test
    void anAnalyzerWithoutTheSolrSidecarIsUnavailable() {
        analyze("{\"text\": \"x\", \"analyzer\": \"standard.lucene\"}").then().statusCode(503)
            .body("error.code", equalTo("ServiceUnavailable"));
    }

    @Test
    void analyzeIsAPost() {
        given().when().get(BASE + "/indexes('words')/search.analyze" + API).then().statusCode(405);
    }
}
