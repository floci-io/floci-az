package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

/** How an index is laid out in its Solr collection: plain functions, no Solr needed. */
@DisplayName("Azure AI Search: the Solr schema of an index")
class SearchSolrSchemaTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String text) {
        try {
            return MAPPER.readValue(text, Map.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static final Map<String, Object> HOTELS = json("""
            {"name": "hotels", "fields": [
              {"name": "id", "type": "Edm.String", "key": true, "searchable": false},
              {"name": "title", "type": "Edm.String", "searchable": true},
              {"name": "description", "type": "Edm.String", "searchable": true, "analyzer": "en.lucene"},
              {"name": "tags", "type": "Collection(Edm.String)", "searchable": true,
               "indexAnalyzer": "keyword", "searchAnalyzer": "whitespace"},
              {"name": "rating", "type": "Edm.Double", "searchable": false},
              {"name": "code", "type": "Edm.String", "searchable": false},
              {"name": "address", "type": "Edm.ComplexType", "fields": [
                {"name": "city", "type": "Edm.String", "searchable": true}]},
              {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                {"name": "kind", "type": "Edm.String", "searchable": true}]}],
             "similarity": {"@odata.type": "#Microsoft.Azure.Search.BM25Similarity", "k1": 1.5, "b": null}}""");

    @Test
    void eachAnalyzerPairIsAFieldTypeWithTheIndexSimilarity() {
        Map<String, Object> schema = SearchSolrSchema.schema(HOTELS);

        List<Map<String, Object>> types = list(schema.get("add-field-type"));
        assertThat(types.stream().map(type -> String.valueOf(type.get("name")).replaceAll("_[0-9a-f]{8}$", ""))
                .toList(), contains("t_standard_lucene__standard_lucene", "t_en_lucene__en_lucene",
                "t_keyword__whitespace"));
        assertThat(types.getFirst().get("analyzer"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.standard.StandardAnalyzer")));
        assertThat(types.get(1).get("analyzer"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.en.EnglishAnalyzer")));
        assertThat(types.get(2).get("indexAnalyzer"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.core.KeywordAnalyzer")));
        assertThat(types.get(2).get("queryAnalyzer"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.core.WhitespaceAnalyzer")));
        assertThat(types.getFirst().get("similarity"),
                equalTo(Map.of("class", "solr.BM25SimilarityFactory", "k1", "1.5", "b", "0.75")));

        List<Map<String, Object>> solrFields = list(schema.get("add-field"));
        assertThat(solrFields.get(2), equalTo(Map.of("name", "tags", "type", types.get(2).get("name"),
                "indexed", true, "stored", true, "multiValued", true)));
    }

    @Test
    void azuresAnalyzersMapToLucenesAndAnUnknownOneToTheStandardAnalyzer() {
        assertThat(SearchSolrSchema.analyzer("fi.lucene"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.fi.FinnishAnalyzer")));
        assertThat(SearchSolrSchema.analyzer("pt-BR.microsoft"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.br.BrazilianAnalyzer")));
        assertThat(SearchSolrSchema.analyzer("zh-Hans.lucene"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.cjk.CJKAnalyzer")));
        assertThat(SearchSolrSchema.analyzer("pl.lucene"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.standard.StandardAnalyzer")));
        assertThat(SearchSolrSchema.analyzer("myCustomAnalyzer"),
                equalTo(Map.of("class", "org.apache.lucene.analysis.standard.StandardAnalyzer")));
        assertThat(String.valueOf(SearchSolrSchema.analyzer("standardasciifolding.lucene")),
                containsString("solr.ASCIIFoldingFilterFactory"));
        assertThat(String.valueOf(SearchSolrSchema.analyzer("pattern")), containsString("\\W+"));
    }

    @Test
    void theClassicSimilarityIsSolrsAndBm25DefaultsAreLucenes() {
        assertThat(SearchSolrSchema.similarity(Map.of("@odata.type", "#Microsoft.Azure.Search.ClassicSimilarity")),
                equalTo(Map.of("class", "solr.ClassicSimilarityFactory")));
        assertThat(SearchSolrSchema.similarity(null),
                equalTo(Map.of("class", "solr.BM25SimilarityFactory", "k1", "1.2", "b", "0.75")));
    }

    @Test
    void theCollectionNameIsTheSameInAnyCaseAndDiffersPerCloud() {
        String name = SearchSolrSchema.collection("AzureCloud", "Svc", "Hotels");

        assertThat(name, matchesPattern("az_[0-9a-f]{32}"));
        assertThat(SearchSolrSchema.collection("azurecloud", "svc", "hotels"), equalTo(name));
        assertThat(SearchSolrSchema.collection("AzureChinaCloud", "svc", "hotels"), not(equalTo(name)));
    }

    private static final Map<String, Object> INVENTORY = json("""
            {"name": "inventory", "fields": [
              {"name": "id", "type": "Edm.String", "key": true, "filterable": true},
              {"name": "name", "type": "Edm.String", "searchable": true, "filterable": true,
               "normalizer": "lowercase"},
              {"name": "rating", "type": "Edm.Double", "filterable": true, "sortable": true},
              {"name": "location", "type": "Edm.GeographyPoint", "filterable": true},
              {"name": "notes", "type": "Edm.String", "searchable": true},
              {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                {"name": "type", "type": "Edm.String", "facetable": true},
                {"name": "beds", "type": "Collection(Edm.ComplexType)", "fields": [
                  {"name": "size", "type": "Edm.Int32", "filterable": true}]}]}]}""");

    @Test
    void eachFilterableSortableOrFacetableFieldHasAValueFieldOfItsType() {
        SearchSolrSchema.Layout layout = SearchSolrSchema.layout(INVENTORY);

        assertThat(layout.valueFields().stream().map(SearchSolrSchema.ValueField::solrName).toList(),
                contains("_v_id", "_v_name", "_v_rating", "_v_location", "_v_rooms.type", "_v_rooms.beds.size"));
        assertThat(layout.scopes(), contains(new SearchSolrSchema.Scope("rooms", "", 1),
                new SearchSolrSchema.Scope("rooms/beds", "rooms", 2)));
        List<Map<String, Object>> fields = list(SearchSolrSchema.schema(INVENTORY).get("add-field"));
        assertThat(fields.stream().filter(field -> "_v_location".equals(field.get("name"))).findFirst().orElseThrow(),
                equalTo(Map.of("name", "_v_location", "type", "location", "indexed", true, "stored", false,
                        "docValues", true, "multiValued", false)));
        assertThat(fields.stream().filter(field -> "_v_rooms.beds.size".equals(field.get("name"))).findFirst()
                .orElseThrow().get("multiValued"), equalTo(true));
    }

    @Test
    void aDocumentHoldsItsValuesAndEachElementOfAComplexCollectionIsAChildDocument() {
        Map<String, Object> stored = json("""
                {"id": "k", "name": "Alpha INN", "rating": "INF", "notes": "quiet",
                 "location": {"type": "Point", "coordinates": [24.9, 60.1]},
                 "rooms": [{"type": "Suite", "beds": [{"size": 2}, {"size": 1}]}, {"type": "Single"}]}""");

        Map<String, Object> document = SearchSolrSchema.document(SearchSolrSchema.layout(INVENTORY), "k", stored);

        assertThat(document.get("_key_"), equalTo("k"));
        assertThat(document.get("_depth_"), equalTo(0));
        assertThat(document.get("_v_name"), equalTo("alpha inn"));
        assertThat(document.get("name"), equalTo("Alpha INN"));
        assertThat(document.get("_v_rating"), equalTo("Infinity"));
        assertThat(document.get("_v_location"), equalTo("60.1,24.9"));
        // Every element's values, for facets.
        assertThat(document.get("_v_rooms.type"), equalTo(List.of("Suite", "Single")));
        List<Map<String, Object>> rooms = list(document.get("_n_rooms"));
        assertThat(rooms, hasSize(2));
        assertThat(rooms.getFirst().get("_key_"), equalTo("_1:k#rooms.0"));
        assertThat(rooms.getFirst().get("_scope_"), equalTo("rooms"));
        assertThat(rooms.getFirst().get("_v_rooms.type"), equalTo("Suite"));
        List<Map<String, Object>> beds = list(rooms.getFirst().get("_n_beds"));
        assertThat(beds.stream().map(bed -> bed.get("_v_rooms.beds.size")).toList(), contains(2, 1));
        assertThat(beds.getFirst().get("_depth_"), equalTo(2));
        assertThat(rooms.get(1), not(hasKey("_n_beds")));
    }

    @Test
    void aNaNIsMarkedRatherThanGivenAValue() {
        Map<String, Object> document = SearchSolrSchema.document(SearchSolrSchema.layout(INVENTORY), "k",
                json("{\"id\": \"k\", \"rating\": \"NaN\"}"));

        assertThat(document, not(hasKey("_v_rating")));
        assertThat(document.get("_nan_"), equalTo(List.of("_v_rating")));
    }

    @Test
    void aComplexCollectionInsideAComplexFieldIsAChildDocumentOfItsOwn() {
        Map<String, Object> definition = json("""
                {"name": "nested", "fields": [
                  {"name": "id", "type": "Edm.String", "key": true},
                  {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                    {"name": "type", "type": "Edm.String", "filterable": true}]},
                  {"name": "address", "type": "Edm.ComplexType", "fields": [
                    {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                      {"name": "type", "type": "Edm.String", "filterable": true}]}]}]}""");
        Map<String, Object> stored = json("""
                {"id": "k", "rooms": [{"type": "Single"}], "address": {"rooms": [{"type": "Suite"}, {"type": "Twin"}]}}""");

        Map<String, Object> document = SearchSolrSchema.document(SearchSolrSchema.layout(definition), "k", stored);

        List<Map<String, Object>> rooms = list(document.get("_n_rooms"));
        assertThat(rooms.stream().map(room -> room.get("_v_rooms.type")).toList(), contains("Single"));
        List<Map<String, Object>> addressRooms = list(document.get("_n_address.rooms"));
        assertThat(addressRooms.stream().map(room -> room.get("_v_address.rooms.type")).toList(),
                contains("Suite", "Twin"));
        assertThat(addressRooms.getFirst().get("_scope_"), equalTo("address/rooms"));
        assertThat(addressRooms.getFirst().get("_key_"), equalTo("_1:k#address.rooms.0"));
    }

    @Test
    void azuresNormalizersFoldCaseAccentsAndArticles() {
        assertThat(SearchNormalizers.of("standard", Map.of()).apply("Ærøskøbing CAFÉ"), equalTo("aeroskobing cafe"));
        assertThat(SearchNormalizers.of("uppercase", Map.of()).apply("straße"), equalTo("STRASSE"));
        assertThat(SearchNormalizers.of("asciifolding", Map.of()).apply("Łódź 東京"), equalTo("Lodz 東京"));
        assertThat(SearchNormalizers.of("elision", Map.of()).apply("l'avion"), equalTo("avion"));
        Map<String, Object> custom = json("""
                {"normalizers": [{"name": "my", "@odata.type": "#Microsoft.Azure.Search.CustomNormalizer",
                  "tokenFilters": ["asciifolding", "uppercase"]}]}""");
        assertThat(SearchNormalizers.of("my", custom).apply("crème"), equalTo("CREME"));
        assertThat(SearchNormalizers.of("unknown", custom).apply("Same"), equalTo("Same"));
        assertThat(SearchNormalizers.of(null, custom).apply("Same"), equalTo("Same"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private static final Map<String, Object> SUGGESTED = json("""
            {"name": "stays", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "name", "type": "Edm.String", "searchable": true, "synonymMaps": ["names"]},
              {"name": "notes", "type": "Edm.String", "searchable": true, "analyzer": "et.lucene"},
              {"name": "description", "type": "Edm.String", "searchable": true, "analyzer": "en.lucene"}],
             "suggesters": [{"name": "sg", "searchMode": "analyzingInfixMatching",
              "sourceFields": ["description", "name", "notes"]}]}""");

    @Test
    void eachSuggesterSourceFieldIsCopiedToAnNGramATermAndAPairField() {
        SearchSolrSchema.Schema schema = SearchSolrSchema.schema(SUGGESTED, Map.of("names", "inn, hotel"));
        List<Map<String, Object>> types = list(schema.commands().get("add-field-type"));
        Map<String, Object> english = type(types, "sg_en_lucene__en_lucene_");
        List<Map<String, Object>> indexFilters = list(map(english.get("indexAnalyzer")).get("filters"));
        // The field's own chain, with the starts of each term cut before the stemmer, which stems them as the query.
        assertThat(indexFilters.stream().map(filter -> filter.get("class")).toList(), contains(
                "solr.EnglishPossessiveFilterFactory", "solr.LowerCaseFilterFactory", "solr.StopFilterFactory",
                "solr.EdgeNGramFilterFactory", "solr.PorterStemFilterFactory"));
        assertThat(indexFilters.get(3), equalTo(Map.of("class", "solr.EdgeNGramFilterFactory", "minGramSize", "1",
                "maxGramSize", "25", "preserveOriginal", "true")));
        assertThat(list(map(english.get("queryAnalyzer")).get("filters")).stream().map(filter -> filter.get("class"))
                .toList(), not(contains("solr.EdgeNGramFilterFactory")));
        // A language with no written-out chain reads as the standard analyzer; synonyms never apply.
        assertThat(list(map(type(types, "sg_et_lucene__et_lucene_").get("indexAnalyzer")).get("filters")).stream()
                .map(filter -> filter.get("class")).toList(),
                contains("solr.LowerCaseFilterFactory", "solr.EdgeNGramFilterFactory"));
        assertThat(String.valueOf(type(types, "sg_standard_lucene__standard_lucene_")),
                not(containsString("Synonym")));

        assertThat(type(types, "ac_terms").get("analyzer"), equalTo(Map.of("tokenizer",
                Map.of("class", "solr.StandardTokenizerFactory"), "filters",
                List.of(Map.of("class", "solr.LowerCaseFilterFactory")))));
        assertThat(list(map(type(types, "ac_shingles").get("analyzer")).get("filters")).getLast(), equalTo(Map.of(
                "class", "solr.ShingleFilterFactory", "minShingleSize", "2", "maxShingleSize", "2",
                "outputUnigrams", "false")));

        List<Map<String, Object>> fields = list(schema.commands().get("add-field"));
        Map<String, Object> ngrams = field(fields, "_sg_description");
        assertThat(ngrams.get("stored"), equalTo(true));
        assertThat(ngrams, not(hasKey("uninvertible")));
        // Faceted: without uninvertible, a schema 1.7 text field facets to nothing.
        for (String name : List.of("_ac_description", "_ac2_description")) {
            assertThat(field(fields, name).get("uninvertible"), equalTo(true));
            assertThat(field(fields, name).get("stored"), equalTo(false));
        }
        assertThat(list(schema.commands().get("add-copy-field")).getFirst(), equalTo(Map.of("source", "description",
                "dest", List.of("_sg_description", "_ac_description", "_ac2_description"))));
        assertThat(list(schema.commands().get("add-copy-field")), hasSize(3));
    }

    @Test
    void anIndexWithoutASuggesterHasNoSuggestFields() {
        assertThat(SearchSolrSchema.schema(HOTELS), not(hasKey("add-copy-field")));
        assertThat(SearchSolrSchema.suggesters(SUGGESTED).getFirst().fields().stream()
                .map(SearchSolrSchema.TextField::path).toList(), contains("description", "name", "notes"));
    }

    private static Map<String, Object> type(List<Map<String, Object>> types, String prefix) {
        return types.stream().filter(type -> String.valueOf(type.get("name")).startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("No field type " + prefix + " in " + types));
    }

    private static Map<String, Object> field(List<Map<String, Object>> fields, String name) {
        return fields.stream().filter(field -> name.equals(field.get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("No field " + name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static final Map<String, Object> VECTORS = json("""
            {"name": "vectors", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "small", "type": "Collection(Edm.Single)", "dimensions": 3, "vectorSearchProfile": "cos"},
              {"name": "other", "type": "Collection(Edm.Half)", "dimensions": 3, "vectorSearchProfile": "cos"},
              {"name": "wide", "type": "Collection(Edm.SByte)", "dimensions": 3072, "vectorSearchProfile": "dot"},
              {"name": "exact", "type": "Collection(Edm.Single)", "dimensions": 3, "vectorSearchProfile": "flat"},
              {"name": "bits", "type": "Collection(Edm.Byte)", "dimensions": 16, "vectorEncoding": "packedBit",
               "vectorSearchProfile": "ham"},
              {"name": "rooms", "type": "Collection(Edm.ComplexType)", "fields": [
                {"name": "v", "type": "Collection(Edm.Single)", "dimensions": 3, "vectorSearchProfile": "cos"}]}],
             "vectorSearch": {
              "algorithms": [
                {"name": "h", "kind": "hnsw"},
                {"name": "d", "kind": "hnsw", "hnswParameters": {"metric": "dotProduct"}},
                {"name": "e", "kind": "exhaustiveKnn"},
                {"name": "x", "kind": "exhaustiveKnn", "exhaustiveKnnParameters": {"metric": "hamming"}}],
              "profiles": [{"name": "cos", "algorithm": "h"}, {"name": "dot", "algorithm": "d"},
                {"name": "flat", "algorithm": "e"}, {"name": "ham", "algorithm": "x"}]}}""");

    @Test
    void eachHnswVectorFieldIsADenseVectorFieldAndTheExactOnesStayOutOfSolr() {
        SearchSolrSchema.Layout layout = SearchSolrSchema.layout(VECTORS);
        assertThat(layout.vectorFields().stream().map(SearchSolrSchema.VectorField::path).toList(),
                contains("small", "other", "wide", "exact", "bits"));
        assertThat(layout.vectorFields().stream().filter(SearchSolrSchema.VectorField::indexed)
                .map(SearchSolrSchema.VectorField::path).toList(), contains("small", "other", "wide"));

        Map<String, Object> schema = SearchSolrSchema.schema(VECTORS);
        List<Map<String, Object>> types = list(schema.get("add-field-type")).stream()
                .filter(type -> "solr.DenseVectorField".equals(type.get("class"))).toList();
        assertThat(types, contains(
                Map.of("name", "vec_f3_cosine", "class", "solr.DenseVectorField", "vectorDimension", 3,
                        "similarityFunction", "cosine", "vectorEncoding", "FLOAT32", "knnAlgorithm", "hnsw"),
                Map.of("name", "vec_b3072_maximum_inner_product", "class", "solr.DenseVectorField",
                        "vectorDimension", 3072, "similarityFunction", "maximum_inner_product",
                        "vectorEncoding", "BYTE", "knnAlgorithm", "hnsw")));
        assertThat(list(schema.get("add-field")).stream()
                .filter(field -> String.valueOf(field.get("name")).startsWith(SearchSolrSchema.VECTOR_PREFIX))
                .map(field -> field.get("name") + ":" + field.get("type")).toList(),
                contains("_vec_small:vec_f3_cosine", "_vec_other:vec_f3_cosine",
                        "_vec_wide:vec_b3072_maximum_inner_product"));
    }

    @Test
    void aDocumentCarriesItsIndexedVectorsButNotAZeroCosineVector() {
        SearchSolrSchema.Layout layout = SearchSolrSchema.layout(VECTORS);
        Map<String, Object> document = SearchSolrSchema.document(layout, "1", Map.of("id", "1",
                "small", List.of(1, 0, 0), "other", List.of(0, 0, 0), "exact", List.of(1, 2, 3),
                "bits", List.of(1, 2)));
        assertThat(document.get("_vec_small"), equalTo(List.of(1, 0, 0)));
        assertThat(document, not(hasKey("_vec_other")));
        assertThat(document, not(hasKey("_vec_exact")));
        assertThat(document, not(hasKey("_vec_bits")));
    }
}
