package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchSolrSchema.Layout;
import io.floci.az.services.search.SearchSolrSchema.VectorField;
import io.floci.az.services.search.SearchVectors.Fused;
import io.floci.az.services.search.SearchVectors.Match;
import io.floci.az.services.search.SearchVectors.Ranked;
import io.floci.az.services.search.SearchVectors.Threshold;
import io.floci.az.services.search.SearchVectors.VectorQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Reading vector queries, scoring their matches and fusing ranked lists: plain functions, no Solr needed. */
@DisplayName("Azure AI Search: vector query scores and fusion")
class SearchVectorsTest {

    private static final Map<String, Object> DEFINITION = Map.of("name", "v", "fields", List.of(
            Map.of("name", "id", "type", "Edm.String", "key", true),
            Map.of("name", "name", "type", "Edm.String"),
            Map.of("name", "cos", "type", "Collection(Edm.Single)", "dimensions", 3, "vectorSearchProfile", "p"),
            Map.of("name", "bits", "type", "Collection(Edm.Byte)", "dimensions", 16, "vectorEncoding", "packedBit",
                    "vectorSearchProfile", "h"),
            Map.of("name", "small", "type", "Collection(Edm.SByte)", "dimensions", 2, "vectorSearchProfile", "p")),
            "vectorSearch", Map.of(
                    "algorithms", List.of(Map.of("name", "a", "kind", "hnsw"),
                            Map.of("name", "b", "kind", "exhaustiveKnn", "exhaustiveKnnParameters",
                                    Map.of("metric", "hamming"))),
                    "profiles", List.of(Map.of("name", "p", "algorithm", "a"), Map.of("name", "h", "algorithm", "b"))));

    private static Layout layout() {
        return SearchSolrSchema.layout(DEFINITION);
    }

    private static VectorField field(String metric) {
        return new VectorField("f", "_vec_f", 2, "Edm.Single", metric, "p", true, false);
    }

    private static String refusal(Runnable action) {
        Refused refused = assertThrows(Refused.class, action::run);
        assertThat(refused.response().getStatus(), equalTo(400));
        return String.valueOf(refused.response().getEntity());
    }

    private static Map<String, Object> query(Object... keysAndValues) {
        Map<String, Object> query = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            query.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return query;
    }

    @Test
    void aQueryIsReadWithItsDefaultsAndEachOfItsFields() {
        VectorQuery read = SearchVectors.read(List.of(query("kind", "vector", "fields", "cos, cos",
                "vector", List.of(1, 0, 0))), layout()).getFirst();
        assertThat(read.fields().size(), equalTo(1));
        assertThat(read.k(), equalTo(SearchVectors.DEFAULT_K));
        assertThat(read.weight(), equalTo(1.0));
        assertThat(read.threshold(), nullValue());
        VectorQuery text = SearchVectors.read(List.of(query("kind", "text", "text", "red apple", "fields", "cos",
                "k", 3, "weight", 0.5, "exhaustive", true, "threshold",
                Map.of("kind", "searchScore", "value", 0.7))), layout()).getFirst();
        assertThat(text.input(), equalTo(new SearchVectorizer.Input("text", "red apple")));
        assertThat(text.k(), equalTo(3));
        assertThat(text.exhaustive(), equalTo(true));
        assertThat(text.threshold(), equalTo(new Threshold("searchScore", 0.7)));
        // A packed-bit field takes one byte for eight dimensions.
        assertThat(SearchVectors.read(List.of(query("kind", "vector", "fields", "bits", "vector", List.of(1, 2))),
                layout()).getFirst().vector(), contains(1, 2));
    }

    @Test
    void aQueryOutsideTheRulesIsRefusedAsAnInvalidVectorQuery() {
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 0))), layout())), containsString("has 2 dimensions, but the field 'cos' has 3"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "name",
                "vector", List.of(1, 0, 0))), layout())), containsString("InvalidVectorQuery"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "sound", "fields", "cos")), layout())),
                containsString("'kind'"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "text", "fields", "cos")), layout())),
                containsString("needs 'text'"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 0, 0), "k", 0)), layout())), containsString("'k'"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 0, 0), "threshold", Map.of("kind", "nearest"))), layout())),
                containsString("'threshold'"));
        // strictPostFilter is a preview mode: refused by the stable versions, served from 2025-08-01-preview.
        for (String stable : List.of("2026-04-01", "2026-10-01", "2025-05-01-preview", "2025-08-01-preview-preview",
                "2025-13-99-preview", "2026-02-30-preview", "x2026-11-01-preview")) {
            assertThat(stable, refusal(() -> SearchVectors.filterMode("strictPostFilter", stable)),
                    containsString("The selected filter mode 'StrictPostFilter' is not supported in this API"
                            + " version."));
        }
        for (String preview : List.of("2025-08-01-preview", "2026-11-01-Preview")) {
            assertThat(preview, SearchVectors.filterMode("strictPostFilter", preview),
                    equalTo(SearchVectors.POST_FILTER));
        }
        assertThat(SearchVectors.filterMode(null, "2026-04-01"), equalTo(SearchVectors.PRE_FILTER));
        assertThat(SearchVectors.filterMode("postFilter", "2026-04-01"), equalTo(SearchVectors.POST_FILTER));
    }

    @Test
    void valuesNoVectorCanHoldAreRefused() {
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, Double.POSITIVE_INFINITY, 0))), layout())), containsString("finite numbers"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "small",
                "vector", List.of(1, 128))), layout())), containsString("whole numbers from -128 to 127"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "small",
                "vector", List.of(1, 0.5))), layout())), containsString("whole numbers"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "bits",
                "vector", List.of(1, 256))), layout())), containsString("from 0 to 255"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 1e39, 0))), layout())), containsString("cannot hold"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 0, 0), "oversampling", 2)), layout())),
                containsString("needs every field it searches to have a compression"));
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", " , ",
                "vector", List.of(1, 0, 0))), layout())), containsString("needs 'fields'"));
        for (Object weight : List.of(0, -1, Double.POSITIVE_INFINITY, "2")) {
            assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                    "vector", List.of(1, 0, 0), "weight", weight)), layout())), containsString("'weight'"));
        }
        assertThat(refusal(() -> SearchVectors.read(List.of(query("kind", "vector", "fields", "cos",
                "vector", List.of(1, 0, 0), "threshold", Map.of("kind", "searchScore",
                        "value", Double.NEGATIVE_INFINITY))), layout())), containsString("'threshold'"));
        assertThat(SearchVectors.read(List.of(query("kind", "vector", "fields", "small", "vector", List.of(-128, 127))),
                layout()).getFirst().vector(), contains(-128, 127));
    }

    @Test
    void lucenesScoresTurnBackIntoTheMetricsOwnValues() {
        assertThat(SearchVectors.similarityFromLucene(SearchSolrSchema.COSINE, (1 + 0.6) / 2), closeTo(0.6, 1e-12));
        assertThat(SearchVectors.similarityFromLucene(SearchSolrSchema.EUCLIDEAN, 1 / (1 + 25.0)),
                closeTo(5, 1e-12));
        assertThat(SearchVectors.similarityFromLucene(SearchSolrSchema.DOT_PRODUCT, 1 + 2.0), closeTo(2, 1e-12));
        assertThat(SearchVectors.similarityFromLucene(SearchSolrSchema.DOT_PRODUCT, 1 / (1 + 3.0)),
                closeTo(-3, 1e-12));
    }

    @Test
    void eachMetricScoresAsTheRecordingsAndLearnShow() {
        // Recorded (.NET SingleVectorSearch): a cosine of 0.92538 scores 0.9305968.
        assertThat(SearchVectors.score(SearchSolrSchema.COSINE, 2 - 1 / 0.9305968), closeTo(0.9305968, 1e-12));
        assertThat(SearchVectors.score(SearchSolrSchema.COSINE, 1), closeTo(1, 1e-12));
        assertThat(SearchVectors.score(SearchSolrSchema.EUCLIDEAN, 3), closeTo(0.25, 1e-12));
        assertThat(SearchVectors.score(SearchSolrSchema.HAMMING, 1), closeTo(0.5, 1e-12));
        assertThat(SearchVectors.score(SearchSolrSchema.DOT_PRODUCT, 0), closeTo(0.5, 1e-12));
        assertThat(SearchVectors.score(SearchSolrSchema.DOT_PRODUCT, 3), closeTo(3, 1e-12));
    }

    @Test
    void exactComparisonFindsTheNearestByEachMetric() {
        List<Number> query = List.of(1, 0);
        Map<String, List<Number>> stored = new LinkedHashMap<>();
        stored.put("far", List.of(0, 1));
        stored.put("near", List.of(2, 0));
        stored.put("odd", List.of(1, 0, 0));
        assertThat(SearchVectors.nearest(field(SearchSolrSchema.COSINE), query, stored, 5).stream()
                .map(Match::key).toList(), contains("near", "far"));
        assertThat(SearchVectors.nearest(field(SearchSolrSchema.EUCLIDEAN), query, stored, 1).getFirst().similarity(),
                closeTo(1, 1e-12));
        assertThat(SearchVectors.nearest(field(SearchSolrSchema.DOT_PRODUCT), query, stored, 1).getFirst().score(),
                closeTo(2, 1e-12));
        assertThat(SearchVectors.similarity(SearchSolrSchema.HAMMING, List.of(0b1010_1010, 0), List.of(0, 1)),
                equalTo(5.0));
        // Only the best k are kept however many are offered; equal scores keep the order they were offered in.
        Map<String, List<Number>> many = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++) {
            many.put("d" + i, List.of(i % 10, 1));
        }
        assertThat(SearchVectors.nearest(field(SearchSolrSchema.EUCLIDEAN), List.of(9, 1), many, 3).stream()
                .map(Match::key).toList(), contains("d9", "d19", "d29"));
    }

    @Test
    void aThresholdBoundsSimilaritiesFromTheRightSideOfEachMetric() {
        List<Match> matches = List.of(new Match("a", 0.9, 0.8), new Match("b", 0.4, 2));
        assertThat(SearchVectors.above(matches, new Threshold("vectorSimilarity", 0.5), SearchSolrSchema.COSINE)
                .stream().map(Match::key).toList(), contains("a", "b"));
        assertThat(SearchVectors.above(matches, new Threshold("vectorSimilarity", 1), SearchSolrSchema.EUCLIDEAN)
                .stream().map(Match::key).toList(), contains("a"));
        assertThat(SearchVectors.above(matches, new Threshold("searchScore", 0.5), SearchSolrSchema.EUCLIDEAN)
                .stream().map(Match::key).toList(), contains("a"));
        assertThat(SearchVectors.above(matches, null, SearchSolrSchema.COSINE), equalTo(matches));
    }

    @Test
    void oneListKeepsItsScoresAndSeveralFuseByWeightedReciprocalRank() {
        Ranked text = new Ranked(null, List.of(new Match("x", 3.2, 3.2), new Match("y", 1.1, 1.1)), 1);
        assertThat(SearchVectors.fuse(List.of(text)), contains(new Fused("x", 3.2), new Fused("y", 1.1)));
        Ranked vector = new Ranked("f", List.of(new Match("y", 0.9, 0.9), new Match("z", 0.8, 0.8)), 2);
        List<Fused> fused = SearchVectors.fuse(List.of(text, vector));
        assertThat(fused.stream().map(Fused::key).toList(), contains("y", "z", "x"));
        assertThat(fused.get(0).score(), closeTo(1 / 61.0 + 2 / 60.0, 1e-12));
        assertThat(fused.get(1).score(), closeTo(2 / 61.0, 1e-12));
        assertThat(fused.get(2).score(), closeTo(1 / 60.0, 1e-12));
        // Ties keep the order in which the lists first found them.
        Ranked other = new Ranked("g", List.of(new Match("w", 1, 1)), 1);
        assertThat(SearchVectors.fuse(List.of(new Ranked("f", List.of(new Match("v", 1, 1)), 1), other)).stream()
                .map(Fused::key).toList(), contains("v", "w"));
    }
}
