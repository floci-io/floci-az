package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchSemantic.Fields;
import io.floci.az.services.search.SearchSemantic.Request;
import io.floci.az.services.search.SearchSemantic.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Reading semantic requests and the stand-in ranker's rules: plain functions, no Solr needed. */
@DisplayName("Azure AI Search: the semantic ranker")
class SearchSemanticTest {

    private static final Map<String, Object> DEFINITION = Map.of("name", "s", "semantic", Map.of(
            "defaultConfiguration", "main",
            "configurations", List.of(
                    Map.of("name", "main", "prioritizedFields", Map.of("titleField", Map.of("fieldName", "name"),
                            "prioritizedContentFields", List.of(Map.of("fieldName", "about"),
                                    Map.of("fieldName", "address/city")),
                            "prioritizedKeywordsFields", List.of(Map.of("fieldName", "tags")))),
                    Map.of("name", "bare", "prioritizedFields", Map.of()))));

    private static Request request(Map<String, Object> sent) {
        return SearchSemantic.read(sent, DEFINITION, true);
    }

    private static String refusal(Runnable action) {
        Refused refused = assertThrows(Refused.class, action::run);
        assertThat(refused.response().getStatus(), equalTo(400));
        return String.valueOf(refused.response().getEntity());
    }

    @Test
    void aRequestTakesItsConfigurationOrTheDefaultAndReadsAnswersAndCaptions() {
        Request read = request(Map.of("queryType", "semantic", "search", "where to sleep",
                "answers", "extractive|count-3,threshold-0.5", "captions", "extractive|highlight-false",
                "debug", "vector|Semantic"));
        assertThat(read.fields(), equalTo(new Fields("name", List.of("about", "address/city"), List.of("tags"))));
        assertThat(read.query(), equalTo("where to sleep"));
        assertThat(read.answers(), equalTo(3));
        assertThat(read.threshold(), equalTo(0.5));
        assertThat(read.captions(), equalTo(true));
        assertThat(read.highlight(), equalTo(false));
        assertThat(read.debug(), equalTo(true));

        Request plain = request(Map.of("search", "x", "semanticQuery", "the question", "semanticConfiguration", "bare",
                "answers", "extractive", "captions", "none"));
        assertThat(plain.fields(), equalTo(new Fields(null, List.of(), List.of())));
        assertThat(plain.query(), equalTo("the question"));
        assertThat(plain.answers(), equalTo(1));
        assertThat(plain.threshold(), equalTo(0.7));
        assertThat(plain.captions(), equalTo(false));

        assertThat(SearchSemantic.asked(Map.of("queryType", "Semantic")), equalTo(true));
        assertThat(SearchSemantic.asked(Map.of("semanticQuery", "q")), equalTo(true));
        assertThat(SearchSemantic.asked(Map.of("queryType", "simple", "semanticConfiguration", "main")),
                equalTo(false));
    }

    @Test
    void aRequestOutsideTheRulesIsRefused() {
        assertThat(refusal(() -> request(Map.of("semanticConfiguration", "nosuch"))),
                containsString("'nosuch' does not exist"));
        assertThat(refusal(() -> request(Map.of("answers", "extractive|count-11"))),
                containsString("between 1 and 10"));
        assertThat(refusal(() -> request(Map.of("answers", "extractive|count-99999999999"))),
                containsString("between 1 and 10"));
        assertThat(refusal(() -> request(Map.of("debug", "semantic|nosuch"))),
                containsString("'nosuch' was not found"));
        assertThat(refusal(() -> request(Map.of("search", "x", "orderby", "name"))),
                containsString("Parameter name: orderby"));
        assertThat(refusal(() -> request(Map.of("captions", "generative"))),
                containsString("Parameter name: captions"));
        assertThat(refusal(() -> request(Map.of("semanticMaxWaitInMilliseconds", 749))),
                containsString("ParameterValueOutOfRange"));
        assertThat(refusal(() -> SearchSemantic.read(Map.of(), DEFINITION, false)),
                containsString("SemanticQueriesNotAvailable"));
        assertThat(refusal(() -> SearchSemantic.fields(Map.of("name", "none"), null)),
                containsString("no default semantic configuration"));
    }

    @Test
    void theRankerScoresTheShareOfTheQueryEachPrioritizedFieldHolds() {
        Request read = request(Map.of("search", "Is there a quiet room near the harbour?",
                "answers", "extractive|count-2", "captions", "extractive", "debug", "semantic"));
        Map<String, Map<String, Object>> stored = Map.of(
                "a", Map.of("name", "Harbour Inn", "about", "A busy place. Rooms are quiet and near the harbour!",
                        "tags", List.of("quiet", "room")),
                "b", Map.of("name", "Hill Hotel", "about", "Far from everything."),
                "c", Map.of("name", "Quiet Lodge", "address", Map.of("city", "Harbour town")));
        Result result = SearchSemantic.rerank(read, List.of("b", "c", "a", "gone"), List.of(3.0, 2.0, 1.0, 0.5),
                stored);
        assertThat(result.documents().stream().map(SearchSemantic.Reranked::key).toList(), contains("a", "c", "b"));
        // Terms: quiet, room, near, harbour. "a": title 1/4, content 3/4 (rooms is not room), keywords 2/4.
        assertThat(result.documents().getFirst().reranker(), equalTo(4 * (0.25 * 0.25 + 0.5 * 0.75 + 0.25 * 0.5)));
        assertThat(result.documents().getFirst().score(), equalTo(1.0));
        assertThat(result.documents().getFirst().captions().getFirst(), equalTo(Map.of("text",
                "A busy place. Rooms are quiet and near the harbour!",
                "highlights", "A busy place. <em>Rooms are quiet and near the harbour!</em>")));
        assertThat(result.documents().get(2).reranker(), equalTo(0.0));
        assertThat(result.documents().get(2).captions().getFirst().get("highlights"), equalTo(""));
        assertThat(((Map<?, ?>) result.documents().getFirst().debug().get("rerankerInput")).get("keywords"),
                equalTo("quiet\r\nroom"));
        // The answer is the best sentence; at 0.75 it passes the default threshold of 0.7.
        assertThat(result.answers(), hasSize(1));
        assertThat(result.answers().getFirst().get("key"), equalTo("a"));
        assertThat(result.answers().getFirst().get("score"), equalTo(0.75));

        // Learn: "*" or an empty query applies no semantic ranking: no reranker scores, no answers.
        Request none = request(Map.of("search", "*", "answers", "extractive|threshold-0"));
        Result unranked = SearchSemantic.rerank(none, List.of("b", "a"), List.of(1.0, 1.0), stored);
        assertThat(unranked.documents().stream().map(SearchSemantic.Reranked::key).toList(), contains("b", "a"));
        assertThat(unranked.documents().getFirst().reranker(), nullValue());
        assertThat(unranked.documents().getFirst().captions(), nullValue());
        assertThat(unranked.answers(), hasSize(0));
    }

    @Test
    void anAnswerMayComeFromPastTheCaptionAndHiddenFieldsAreNeverShown() {
        Map<String, Object> definition = Map.of("name", "s",
                "fields", List.of(Map.of("name", "about", "type", "Edm.String"),
                        Map.of("name", "secret", "type", "Edm.String", "retrievable", false)),
                "semantic", Map.of("configurations", List.of(Map.of("name", "main", "prioritizedFields", Map.of(
                        "prioritizedContentFields", List.of(Map.of("fieldName", "about"),
                                Map.of("fieldName", "secret")))))));
        Request read = SearchSemantic.read(Map.of("search", "where is the quiet harbour", "answers", "extractive",
                "captions", "extractive"), definition, true);
        assertThat(read.fields().content(), contains("about"));
        String filler = "Nothing to see in this sentence at all. ".repeat(10);
        Result result = SearchSemantic.rerank(read, List.of("a"), List.of(1.0), Map.of("a", Map.of(
                "about", filler + "The quiet harbour is to the north.", "secret", "The quiet harbour code is 1234.")));
        assertThat(result.answers().getFirst().get("text"), equalTo("The quiet harbour is to the north."));
        assertThat(String.valueOf(result.documents().getFirst().captions()), not(containsString("1234")));
    }

    @Test
    void aLongCaptionIsCutAtASentenceEnd() {
        String sentence = "This sentence is exactly fifty characters long ok. ";
        String passage = SearchSemantic.passage(sentence.repeat(10));
        assertThat(passage.length() <= SearchSemantic.CAPTION_LENGTH, equalTo(true));
        assertThat(passage.endsWith("ok."), equalTo(true));
        assertThat(SearchSemantic.passage("x".repeat(400)).length(), equalTo(SearchSemantic.CAPTION_LENGTH));
    }
}
