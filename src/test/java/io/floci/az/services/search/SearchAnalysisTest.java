package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * How an index's analysis maps to Solr factories, how synonym maps enter a field's query chain, and the normalizers
 * run in Java. Solr building each factory is checked by {@code SearchSolrDockerTest}.
 */
@DisplayName("Azure AI Search: analyzers, synonyms and normalizers")
class SearchAnalysisTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String text) {
        try {
            return MAPPER.readValue(text, Map.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static final Map<String, Object> CUSTOM = json("""
            {"name": "custom", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "body", "type": "Edm.String", "searchable": true, "analyzer": "mine",
               "synonymMaps": ["amenities"]},
              {"name": "story", "type": "Edm.String", "searchable": true, "analyzer": "en.lucene",
               "synonymMaps": ["amenities"]},
              {"name": "plain", "type": "Edm.String", "searchable": true}],
             "analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "mine",
               "tokenizer": "my_tokens", "tokenFilters": ["lowercase", "my_stop", "asciifolding"],
               "charFilters": ["html_strip", "my_map"]}],
             "tokenizers": [{"@odata.type": "#Microsoft.Azure.Search.PatternTokenizer", "name": "my_tokens",
               "pattern": "\\\\s+", "flags": "CASE_INSENSITIVE|COMMENTS"}],
             "tokenFilters": [{"@odata.type": "#Microsoft.Azure.Search.StopwordsTokenFilter", "name": "my_stop",
               "stopwords": ["the", "a"]}],
             "charFilters": [{"@odata.type": "#Microsoft.Azure.Search.MappingCharFilter", "name": "my_map",
               "mappings": ["ph=>f", "qu => k"]}]}""");

    @Test
    void aCustomAnalyzerBecomesItsChainOfSolrFactoriesWithItsWordListsAsFiles() {
        SearchAnalysis.Files files = new SearchAnalysis.Files();
        Map<String, Object> analyzer = SearchAnalysis.chain("mine", CUSTOM, files).orElseThrow().json(true);

        List<Map<String, Object>> charFilters = list(analyzer.get("charFilters"));
        assertThat(charFilters.stream().map(filter -> filter.get("class")).toList(),
                contains("solr.HTMLStripCharFilterFactory", "solr.MappingCharFilterFactory"));
        Map<String, Object> tokenizer = map(analyzer.get("tokenizer"));
        assertThat(tokenizer.get("class"), equalTo("solr.PatternTokenizerFactory"));
        assertThat(tokenizer.get("pattern"), equalTo("(?ix)\\s+"));
        assertThat(list(analyzer.get("filters")).stream().map(filter -> filter.get("class")).toList(),
                contains("solr.LowerCaseFilterFactory", "solr.StopFilterFactory", "solr.ASCIIFoldingFilterFactory"));

        // The stop words and the mappings are files of the collection, named by their content.
        assertThat(files.byPath().keySet(), hasSize(2));
        String mappings = String.valueOf(charFilters.get(1).get("mapping"));
        assertThat(mappings, startsWith("mappings/"));
        assertThat(files.byPath().get(mappings), equalTo("\"ph\" => \"f\"\n\"qu\" => \"k\"\n"));
    }

    @Test
    void aFieldNamingASynonymMapGetsTheMapInItsQueryChainOnly() {
        SearchSolrSchema.Schema schema = SearchSolrSchema.schema(CUSTOM,
                Map.of("amenities", "wifi, internet\n# a comment\n\nmotel => inn"));

        List<Map<String, Object>> types = list(schema.commands().get("add-field-type"));
        Map<String, Object> body = types.stream()
                .filter(type -> String.valueOf(type.get("name")).contains("__s_")
                        && map(type.get("queryAnalyzer")).get("tokenizer").toString().contains("Pattern"))
                .findFirst().orElseThrow();
        assertThat(list(map(body.get("indexAnalyzer")).get("filters")).stream().map(f -> f.get("class")).toList(),
                not(hasItem("solr.SynonymGraphFilterFactory")));
        List<Map<String, Object>> query = list(map(body.get("queryAnalyzer")).get("filters"));
        // Right after the lower-casing, so the filters after it see the synonyms.
        assertThat(query.stream().map(filter -> filter.get("class")).toList(), contains("solr.LowerCaseFilterFactory",
                "solr.SynonymGraphFilterFactory", "solr.StopFilterFactory", "solr.ASCIIFoldingFilterFactory"));
        String file = String.valueOf(query.get(1).get("synonyms"));
        assertThat(schema.files().get(file), equalTo("wifi, internet\n# a comment\nmotel => inn\n"));

        // A language analyzer is written out as its chain, so its stemming stays after the synonyms.
        Map<String, Object> story = types.stream()
                .filter(type -> String.valueOf(type.get("name")).contains("__s_") && !type.equals(body))
                .findFirst().orElseThrow();
        assertThat(map(story.get("queryAnalyzer")).toString(), containsString(
                "solr.SynonymGraphFilterFactory"));
    }

    @Test
    void aFieldNamingAMapTheServiceDoesNotHaveGetsNoSynonymFilter() {
        SearchSolrSchema.Schema schema = SearchSolrSchema.schema(CUSTOM, Map.of());
        assertThat(schema.files().keySet().stream().filter(path -> path.startsWith("synonyms/")).toList(),
                hasSize(0));
        for (Map<String, Object> type : list(schema.commands().get("add-field-type"))) {
            assertThat(type.toString(), not(containsString("SynonymGraph")));
        }
    }

    @Test
    void regexFlagsBecomeInlineFlagsAndLiteralQuotesThePattern() {
        assertThat(SearchAnalysis.withFlags("\\W+", null), equalTo("\\W+"));
        assertThat(SearchAnalysis.withFlags("a.b", "CASE_INSENSITIVE|MULTILINE"), equalTo("(?im)a.b"));
        assertThat(SearchAnalysis.withFlags("a|b", "LITERAL"), equalTo("\\Qa|b\\E"));
    }

    @Test
    void theNamesAnIndexKnowsArePredefinedOrItsOwn() {
        assertThat(SearchAnalysis.knowsAnalyzer("en.microsoft", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsAnalyzer("mine", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsAnalyzer("nosuch", CUSTOM), equalTo(false));
        assertThat(SearchAnalysis.knowsTokenizer("my_tokens", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsTokenizer("whitespace", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsTokenFilter("my_stop", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsTokenFilter("porter_stem", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsTokenFilter("nosuch", CUSTOM), equalTo(false));
        assertThat(SearchAnalysis.knowsCharFilter("html_strip", CUSTOM), equalTo(true));
        assertThat(SearchAnalysis.knowsCharFilter("my_map", CUSTOM), equalTo(true));
        assertThat(SearchNormalizers.exists("lowercase", CUSTOM), equalTo(true));
        assertThat(SearchNormalizers.exists("nosuch", CUSTOM), equalTo(false));
    }

    @Test
    void anIndexAnalyzerAfterAGraphFilterIsFlattened() {
        Map<String, Object> definition = json("""
                {"analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "wd",
                  "tokenizer": "whitespace", "tokenFilters": ["word_delimiter"]}]}""");
        SearchAnalysis.Chain chain = SearchAnalysis.chain("wd", definition, new SearchAnalysis.Files()).orElseThrow();
        assertThat(list(chain.json(true).get("filters")).getLast().get("class"),
                equalTo("solr.FlattenGraphFilterFactory"));
        assertThat(list(chain.json(false).get("filters")), hasSize(1));
        assertThat(chain.json(false), not(hasKey("charFilters")));
    }

    // ── Normalizers ──────────────────────────────────────────────────────────

    @Test
    void asciiFoldingFoldsCompatibilityFormsAsTheRecordingShows() {
        // java CustomAnalyzerTests: the asciifolding normalizer over a text of enclosed numbers.
        assertThat(SearchNormalizers.fold("Item ① in my ⑽ point rant is that 75０℉ is uncomfortably warm."),
                equalTo("Item 1 in my (10) point rant is that 750F is uncomfortably warm."));
        assertThat(SearchNormalizers.fold("Łódź 東京"), equalTo("Lodz 東京"));
    }

    @Test
    void aCustomNormalizerRunsItsCharFiltersThenItsTokenFilters() {
        Map<String, Object> definition = json("""
                {"normalizers": [{"@odata.type": "#Microsoft.Azure.Search.CustomNormalizer", "name": "tidy",
                  "charFilters": ["dashes", "map"], "tokenFilters": ["my_elision", "lowercase"]}],
                 "charFilters": [
                  {"@odata.type": "#Microsoft.Azure.Search.PatternReplaceCharFilter", "name": "dashes",
                   "pattern": "-+", "replacement": " "},
                  {"@odata.type": "#Microsoft.Azure.Search.MappingCharFilter", "name": "map",
                   "mappings": ["a=>b", "aa=>c"]}],
                 "tokenFilters": [{"@odata.type": "#Microsoft.Azure.Search.ElisionTokenFilter", "name": "my_elision",
                   "articles": ["dell"]}]}""");
        // The longest mapping wins: aa is c, a lone a is b.
        assertThat(SearchNormalizers.of("tidy", definition).apply("dell'aaa--X"), equalTo("cb x"));
    }

    @Test
    void theLanguageNormalizationsAreLucenes() {
        assertThat(SearchNormalizers.german("häuser strasse über aeroplane quelle"),
                equalTo("hauser strasse uber aroplane quelle"));
        assertThat(SearchNormalizers.scandinavian("Blåbærsyltetøj Räksmörgås", false),
                equalTo("Blåbærsyltetøj Ræksmørgås"));
        assertThat(SearchNormalizers.scandinavian("Blåbærsyltetøj aao", true), equalTo("Blabarsyltetoj ao"));
        assertThat(SearchNormalizers.cjkWidth("ＡＢＣ１ ｶﾞｷ"), equalTo("ABC1 ガキ"));
        // Only a half-width sound mark combines: a decomposed accent elsewhere stays as it is.
        assertThat(SearchNormalizers.cjkWidth("cafe\u0301 \uff8a\uff9f"), equalTo("cafe\u0301 \u30d1"));
        assertThat(SearchNormalizers.arabic("أحمد"), equalTo("احمد"));
        // Persian letters in their Arabic forms: keheh is kaf, Farsi yeh is yeh, heh goal is heh.
        assertThat(SearchNormalizers.persian("\u06a9\u06cc\u06c1"), equalTo("\u0643\u064a\u0647"));
    }

    @Test
    void namesThatReadTheSameGetFieldTypesOfTheirOwn() {
        SearchSolrSchema.TextField dashed = new SearchSolrSchema.TextField("a", "a", false, "my-a", "my-a", "my-map");
        SearchSolrSchema.TextField underscored = new SearchSolrSchema.TextField("b", "b", false, "my_a", "my_a",
                "my_map");
        SearchSolrSchema.TextField upper = new SearchSolrSchema.TextField("c", "c", false, "My-A", "My-A", "my-map");
        assertThat(dashed.typeName(), not(equalTo(underscored.typeName())));
        assertThat(dashed.typeName(), not(equalTo(upper.typeName())));
        assertThat(dashed.typeName(), equalTo(new SearchSolrSchema.TextField("d", "d", true, "my-a", "my-a",
                "my-map").typeName()));
    }

    @Test
    void synonymTermsWithoutALetterOrDigitAreLeftOutOfTheFileSolrReads() {
        assertThat(SearchSynonymMaps.solrLines("and, &\n# kept\n\n- , -- => dash\nplus, +, more => extra\na, b"),
                contains("and", "# kept", "plus, more => extra", "a, b"));
    }

    @Test
    void aLetterTokenizerFieldAlsoLeavesOutTermsOfDigitsOnly() {
        assertThat(SearchSynonymMaps.solrLines("123, onetwothree\na1, b", true), contains("onetwothree", "a1, b"));
        assertThat(SearchSynonymMaps.solrLines("123, onetwothree", false), contains("123, onetwothree"));
    }

    @Test
    void aReplacementNamesOnlyGroupsThePatternHas() {
        Pattern pattern = Pattern.compile("(a)(?<rest>b)");
        assertThat(SearchAnalysis.invalidReplacement(pattern, "$1${rest}\\$").isPresent(), equalTo(false));
        assertThat(SearchAnalysis.invalidReplacement(pattern, "$3").isPresent(), equalTo(true));
        assertThat(SearchAnalysis.invalidReplacement(pattern, "${none}").isPresent(), equalTo(true));
        assertThat(SearchAnalysis.invalidReplacement(pattern, "$x").isPresent(), equalTo(true));
        assertThat(SearchAnalysis.invalidReplacement(pattern, "end\\").isPresent(), equalTo(true));
    }

    @Test
    void aNormalizerPatternThatBacktracksWithoutEndLeavesThatValueAsItIsEveryTime() {
        Map<String, Object> definition = json("""
                {"normalizers": [{"@odata.type": "#Microsoft.Azure.Search.CustomNormalizer", "name": "slow",
                  "charFilters": ["evil"]}],
                 "charFilters": [{"@odata.type": "#Microsoft.Azure.Search.PatternReplaceCharFilter", "name": "evil",
                   "pattern": "^((a+)\\\\2?)+$", "replacement": "x"}]}""");
        UnaryOperator<String> slow = SearchNormalizers.of("slow", definition);
        // About a minute of backtracking without the bound: a backreference defeats Java's own guards.
        String value = "a".repeat(30) + "!";
        long start = System.nanoTime();
        assertThat(slow.apply(value), equalTo(value));
        // The next value is still normalized, and the slow one comes out the same again, through another instance
        // too: a document and a filter's literal agree.
        assertThat(slow.apply("aa"), equalTo("x"));
        assertThat(SearchNormalizers.of("slow", definition).apply(value), equalTo(value));
        assertThat((System.nanoTime() - start) / 1_000_000, lessThan(2_000L));
    }

    @Test
    void theMappingCharFilterStillPrefersTheLongestKeyAtEachPosition() {
        UnaryOperator<String> mapping = SearchNormalizers.mapping(List.of("a=>1", "ab=>2", "abc=>3", "b=>4", "x=>"));
        assertThat(mapping.apply("abcabxab b"), equalTo("322 4"));
    }

    @Test
    void theLayoutOfADefinitionIsBuiltOnceForTheSameText() throws IOException {
        // A definition read from storage again is a new object with the same text.
        Map<String, Object> again = json(MAPPER.writeValueAsString(CUSTOM));
        assertThat(SearchSolrSchema.layout(CUSTOM), sameInstance(SearchSolrSchema.layout(again)));
    }

    @Test
    void analysisRunsInACollectionOfItsOwnKeepingAtMostSoManyFieldTypes() {
        SearchSolrClient client = mock(SearchSolrClient.class);
        SearchAnalyze analyze = new SearchAnalyze(mock(SearchIndexes.class), mock(SearchIndexSync.class), client);
        SearchSolrManager.Engine engine = new SearchSolrManager.Engine("c1", URI.create("http://localhost:1"), 1);
        for (int i = 0; i <= SearchAnalyze.TYPES_KEPT; i++) {
            analyze.analyzeIn(engine, "x_" + i, Map.of(), new SearchAnalysis.Files(), "text");
        }
        // Made once in the container, never an index's collection; the same type again needs no schema call, and
        // past the limit the least recently used goes.
        analyze.analyzeIn(engine, "x_5", Map.of(), new SearchAnalysis.Files(), "text");
        verify(client, times(1)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        verify(client, times(SearchAnalyze.TYPES_KEPT + 1)).hasFieldType(any(), any(), any());
        verify(client).schema(any(), eq(SearchAnalyze.COLLECTION),
                eq(Map.of("delete-field-type", Map.of("name", "x_0"))));
        verify(client, times(SearchAnalyze.TYPES_KEPT + 2)).analyze(any(), eq(SearchAnalyze.COLLECTION), any(),
                any());
        // A new container gets the collection again, with no types.
        SearchSolrManager.Engine next = new SearchSolrManager.Engine("c2", URI.create("http://localhost:1"), 2);
        analyze.analyzeIn(next, "x_5", Map.of(), new SearchAnalysis.Files(), "text");
        verify(client, times(2)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        verify(client, times(SearchAnalyze.TYPES_KEPT + 2)).hasFieldType(any(), any(), any());
    }

    @Test
    void anOptionPastTheInt32RangeIsRefusedRatherThanWrappedIntoRange() {
        Map<String, Object> definition = json("""
                {"tokenizers": [{"@odata.type": "#Microsoft.Azure.Search.EdgeNGramTokenizer", "name": "grams",
                  "minGram": 4294967297}]}""");
        assertThat(SearchAnalysis.invalidOption(definition).orElse(""), containsString("'minGram'"));
    }

    @Test
    void aPathHierarchyTokenizerDropsPathsLongerThanItsMaximum() {
        Map<String, Object> definition = json("""
                {"analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "paths",
                  "tokenizer": "short"}],
                 "tokenizers": [{"@odata.type": "#Microsoft.Azure.Search.PathHierarchyTokenizerV2", "name": "short",
                   "maxTokenLength": 10}]}""");
        Map<String, Object> analyzer = SearchSolrSchema.analyzer("paths", definition, new SearchAnalysis.Files(),
                true);
        assertThat(analyzer.toString(), containsString("solr.LengthFilterFactory"));
        assertThat(analyzer.toString(), containsString("max=10"));
    }

    @Test
    void synonymRulesPassThroughTheFieldsCharFiltersAndKeepTheTokenizersOptions() {
        UnaryOperator<String> hyphens = SearchNormalizers.mapping(List.of("-=>_"));
        assertThat(SearchSynonymMaps.solrLines("e-mail, mail\nwifi, wlan", false, hyphens),
                contains("e_mail, mail", "wifi, wlan"));
        // A comma a char filter makes stays inside its term.
        UnaryOperator<String> commas = SearchNormalizers.mapping(List.of("+=>,"));
        assertThat(SearchSynonymMaps.solrLines("a+b, c", false, commas), contains("a\\,b, c"));
    }

    @Test
    void aPatternTokenizerSplitsTheSynonymRulesAsItSplitsTheTextAndATermItLeavesNoTokenOfGoes() {
        Map<String, Object> definition = json("""
                {"fields": [{"name": "id", "type": "Edm.String", "key": true},
                  {"name": "body", "type": "Edm.String", "searchable": true, "analyzer": "dashes",
                   "synonymMaps": ["rules"]}],
                 "analyzers": [{"@odata.type": "#Microsoft.Azure.Search.CustomAnalyzer", "name": "dashes",
                  "tokenizer": "split"}],
                 "tokenizers": [{"@odata.type": "#Microsoft.Azure.Search.PatternTokenizer", "name": "split",
                   "pattern": "[-\\\\s]+"}]}""");
        SearchSolrSchema.Schema schema = SearchSolrSchema.schema(definition, Map.of("rules", "e-mail, post\n--, dash"));
        // Split in Java, read back by a whitespace tokenizer: Solr cannot hand the pattern to the rules' tokenizer.
        assertThat(schema.commands().toString(), containsString("tokenizerFactory=solr.WhitespaceTokenizerFactory"));
        assertThat(schema.files().values(), hasItem("e mail, post\ndash\n"));

        Pattern quoted = Pattern.compile("'([^']*)'");
        assertThat(SearchAnalysis.patternTokens(Pattern.compile("[-\\s]+"), -1, "-e-mail-"), contains("e", "mail"));
        assertThat(SearchAnalysis.patternTokens(quoted, 1, "'a' '' 'b'"), contains("a", "b"));
    }

    @Test
    void theAnalysisCollectionIsMadeAgainAfterSoManyTypesSoTheirWordListsGo() {
        SearchSolrClient client = mock(SearchSolrClient.class);
        SearchAnalyze analyze = new SearchAnalyze(mock(SearchIndexes.class), mock(SearchIndexSync.class), client);
        SearchSolrManager.Engine engine = new SearchSolrManager.Engine("c1", URI.create("http://localhost:1"), 1);
        for (int i = 0; i < SearchAnalyze.TYPES_BEFORE_REMAKING; i++) {
            analyze.analyzeIn(engine, "x_" + i, Map.of(), new SearchAnalysis.Files(), "text");
        }
        verify(client, times(1)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        // A type still kept needs no new collection; the next new one does.
        analyze.analyzeIn(engine, "x_" + (SearchAnalyze.TYPES_BEFORE_REMAKING - 1), Map.of(),
                new SearchAnalysis.Files(), "text");
        verify(client, times(1)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        analyze.analyzeIn(engine, "new", Map.of(), new SearchAnalysis.Files(), "text");
        verify(client, times(2)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
    }

    @Test
    void aPatternTokenizerThatBacktracksWithoutEndLeavesTheRuleTermOutInsteadOfHoldingTheIndex() {
        // About a minute of backtracking without the bound, as for a normalizer's pattern.
        Pattern evil = Pattern.compile("^((a+)\\2?)+$");
        long start = System.nanoTime();
        assertThat(SearchAnalysis.patternTokens(evil, -1, "a".repeat(30) + "!"), hasSize(0));
        assertThat((System.nanoTime() - start) / 1_000_000, lessThan(2_000L));
        assertThat(SearchAnalysis.patternTokens(evil, -1, "b-a"), contains("b-a"));
    }

    @Test
    void anAnalysisCollectionWhoseMakingFailedIsMadeByTheNextRequest() {
        SearchSolrClient client = mock(SearchSolrClient.class);
        SearchAnalyze analyze = new SearchAnalyze(mock(SearchIndexes.class), mock(SearchIndexSync.class), client);
        SearchSolrManager.Engine engine = new SearchSolrManager.Engine("c1", URI.create("http://localhost:1"), 1);
        analyze.analyzeIn(engine, "kept", Map.of(), new SearchAnalysis.Files(), "text");
        for (int i = 1; i < SearchAnalyze.TYPES_BEFORE_REMAKING; i++) {
            analyze.analyzeIn(engine, "x_" + i, Map.of(), new SearchAnalysis.Files(), "text");
        }
        // The remake deletes the collection, then Solr fails to make it again.
        doThrow(new SearchSolrClient.SolrError(500, "busy")).doNothing()
                .when(client).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        assertThrows(SearchSolrClient.SolrError.class,
                () -> analyze.analyzeIn(engine, "new", Map.of(), new SearchAnalysis.Files(), "text"));
        // A type it knew before is no reason to skip making it: the collection is gone.
        analyze.analyzeIn(engine, "x_5", Map.of(), new SearchAnalysis.Files(), "text");
        verify(client, times(3)).createCollection(any(), eq(SearchAnalyze.COLLECTION), any(), any());
        verify(client, times(SearchAnalyze.TYPES_BEFORE_REMAKING + 1)).hasFieldType(any(), any(), any());
    }
}
