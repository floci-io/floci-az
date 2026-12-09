package io.floci.az.services.search;

import io.floci.az.services.search.SearchConnectionStrings.Cosmos;
import io.floci.az.services.search.SearchSkills.Node;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The parts of an indexer run that need no service: connection strings, mapping functions and skills. */
@DisplayName("Azure AI Search: indexer parts")
class SearchIndexerPartsTest {

    // ── Connection strings ───────────────────────────────────────────────────

    @Test
    void twoSelectorsIntoOneIndexFromContextsOfOneNameKeyTheirRowsApart() {
        Map<String, Object> skillset = Map.of("indexProjections", Map.of("selectors", List.of(
                selector("/document/left/pages/*"), selector("/document/right/pages/*"))));
        Node root = SearchSkills.tree(Map.of("left", Map.of("pages", List.of("a", "b")),
                "right", Map.of("pages", List.of("c"))));
        List<String> keys = SearchSkills.project(skillset, root, "p").stream()
                .map(SearchSkills.Projected::keySuffix).toList();
        assertThat(keys, contains("pages_0", "pages_1", "pages-2_0"));
    }

    private static Map<String, Object> selector(String context) {
        return Map.of("targetIndexName", "chunks", "parentKeyFieldName", "parent", "sourceContext", context,
                "mappings", List.of(Map.of("name", "text", "source", context)));
    }

    @Test
    void aStorageConnectionStringNamesItsAccountInEachForm() {
        assertThat(SearchConnectionStrings.storageAccount("DefaultEndpointsProtocol=https;AccountName=acct;"
                + "AccountKey=a2V5;EndpointSuffix=core.windows.net"), equalTo(Optional.of("acct")));
        assertThat(SearchConnectionStrings.storageAccount("BlobEndpoint=https://acct.blob.core.windows.net/;"
                + "SharedAccessSignature=sv=2024&sig=x"), equalTo(Optional.of("acct")));
        assertThat(SearchConnectionStrings.storageAccount("BlobEndpoint=http://127.0.0.1:4577/acct;"),
                equalTo(Optional.of("acct")));
        assertThat(SearchConnectionStrings.storageAccount("TableEndpoint=http://localhost:4577/acct-table"),
                equalTo(Optional.of("acct")));
        // A path names the account on any host, a dotted one included.
        assertThat(SearchConnectionStrings.storageAccount("BlobEndpoint=http://host.docker.internal:4577/acct;"
                + "SharedAccessSignature=sv=2024&sig=x"), equalTo(Optional.of("acct")));
        assertThat(SearchConnectionStrings.storageAccount("UseDevelopmentStorage=true"),
                equalTo(Optional.of("devstoreaccount1")));
        assertThat(SearchConnectionStrings.storageAccount("ResourceId=/subscriptions/s/resourceGroups/rg/providers/"
                + "Microsoft.Storage/storageAccounts/acct;"), equalTo(Optional.of("acct")));
        assertThat(SearchConnectionStrings.storageAccount("nothing here"), equalTo(Optional.empty()));
    }

    @Test
    void aCosmosConnectionStringNamesItsAccountAndDatabase() {
        assertThat(SearchConnectionStrings.cosmos("AccountEndpoint=https://acct.documents.azure.com:443/;"
                + "AccountKey=a2V5==;Database=db"), equalTo(Optional.of(new Cosmos("acct", "db"))));
        assertThat(SearchConnectionStrings.cosmos("AccountEndpoint=http://localhost:4577/acct-cosmos/;Database=db"),
                equalTo(Optional.of(new Cosmos("acct", "db"))));
        assertThat(SearchConnectionStrings.cosmos("ResourceId=/subscriptions/s/resourceGroups/rg/providers/"
                + "Microsoft.DocumentDB/databaseAccounts/acct;Database=db"),
                equalTo(Optional.of(new Cosmos("acct", "db"))));
    }

    // ── Mapping functions ────────────────────────────────────────────────────

    private static Map<String, Object> mapping(String function, Map<String, Object> parameters) {
        Map<String, Object> mappingFunction = new LinkedHashMap<>();
        mappingFunction.put("name", function);
        mappingFunction.put("parameters", parameters);
        return Map.of("sourceFieldName", "s", "targetFieldName", "t", "mappingFunction", mappingFunction);
    }

    @Test
    void base64EncodeWritesAUrlTokenAndDecodeReadsItBack() {
        // .NET's HttpServerUtility.UrlTokenEncode: URL-safe, the padding as its count.
        assertThat(SearchIndexerMappings.apply(mapping("base64Encode", null), "a?b"), equalTo("YT9i0"));
        assertThat(SearchIndexerMappings.apply(mapping("base64Encode", null), "ab"), equalTo("YWI1"));
        assertThat(SearchIndexerMappings.apply(mapping("base64Decode", null), "YWI1"), equalTo("ab"));
        assertThat(SearchIndexerMappings.apply(mapping("base64Encode",
                Map.of("useHttpServerUtilityUrlTokenEncode", false)), "ab"), equalTo("YWI="));
    }

    @Test
    void theOtherFunctionsDoWhatLearnSays() {
        assertThat(SearchIndexerMappings.apply(mapping("extractTokenAtPosition",
                Map.of("delimiter", " ", "position", 1)), "Jane Doe"), equalTo("Doe"));
        assertThat(SearchIndexerMappings.apply(mapping("jsonArrayToStringCollection", null), "[\"a\", \"b\"]"),
                equalTo(List.of("a", "b")));
        assertThat(SearchIndexerMappings.apply(mapping("urlEncode", null), "a b&c"), equalTo("a+b%26c"));
        assertThat(SearchIndexerMappings.apply(mapping("urlDecode", null), "a+b%26c"), equalTo("a b&c"));
        // A malformed escape fails the item, not the run.
        assertThrows(SearchIndexerMappings.MappingFailed.class,
                () -> SearchIndexerMappings.apply(mapping("urlDecode", null), "100%"));
        assertThat(String.valueOf(SearchIndexerMappings.apply(mapping("fixedLengthEncode", null), "x".repeat(5000)))
                .length(), equalTo(43));
        assertThrows(SearchIndexerMappings.MappingFailed.class,
                () -> SearchIndexerMappings.apply(mapping("jsonArrayToStringCollection", null), "not json"));
    }

    @Test
    void aMappingWithOnlyASourceTargetsTheSameNameWithNoFunction() {
        Map<String, Object> normalised = SearchIndexerMappings.normalise(Map.of("sourceFieldName", "title"), false);
        assertThat(normalised.get("targetFieldName"), equalTo("title"));
        assertThat(normalised.get("mappingFunction"), nullValue());
        // An output mapping targets the last named segment of its path.
        assertThat(SearchIndexerMappings.normalise(Map.of("sourceFieldName", "/document/pages/*/vector"), true)
                .get("targetFieldName"), equalTo("vector"));
    }

    // ── Skills ───────────────────────────────────────────────────────────────

    @Test
    void splitCutsPagesAtSentenceEndsWithOverlapAndALimit() {
        String text = "One two three. Four five six. Seven eight nine.";
        List<String> pages = SearchSkills.split(Map.of("textSplitMode", "pages", "maximumPageLength", 30), text);
        assertThat(pages, contains("One two three. Four five six.", "Seven eight nine."));
        assertThat(pages.stream().map(String::length).toList(), everyItem(lessThanOrEqualTo(30)));

        List<String> overlapping = SearchSkills.split(Map.of("textSplitMode", "pages", "maximumPageLength", 20,
                "pageOverlapLength", 5, "maximumPagesToTake", 2), text);
        assertThat(overlapping.size(), equalTo(2));
        assertThat(overlapping.get(1), startsWith("hree."));

        assertThat(SearchSkills.split(Map.of("textSplitMode", "sentences"), text),
                contains("One two three.", "Four five six.", "Seven eight nine."));
        assertThat(SearchSkills.split(Map.of("textSplitMode", "pages", "unit", "azureOpenAITokens",
                "maximumPageLength", 4), text), contains("One two three. Four", "five six. Seven eight", "nine."));
    }

    @Test
    void aPathWithAStarFansOutUnlessTheContextBindsIt() {
        Node root = SearchSkills.tree(Map.of("pages", List.of("a", "b")));
        assertThat(SearchSkills.value(root, "/document/pages/*"), equalTo(List.of("a", "b")));
        List<SearchSkills.Instance> pages = SearchSkills.instances(
                SearchSkills.instances(new SearchSkills.Instance(List.of(), List.of(root), List.of()), "/document")
                        .getFirst(), "/document/pages/*");
        assertThat(SearchSkills.value(pages.get(1), "/document/pages/*"), equalTo("b"));
        assertThat(pages.get(1).positions(), equalTo(List.of(1)));
    }

    @Test
    void anExpressionReadsPathsLiteralsAndOperators() {
        Node root = SearchSkills.tree(Map.of("rating", 4, "language", "fr"));
        SearchSkills.Instance at = new SearchSkills.Instance(List.of(), List.of(root), List.of());
        assertThat(new SearchSkills.Expression(" $(/document/rating) >= 3 && $(/document/language) != 'en'", at)
                .evaluate(), equalTo(true));
        assertThat(new SearchSkills.Expression("$(/document/missing) == null", at).evaluate(), equalTo(true));
        assertThat(new SearchSkills.Expression("($(/document/rating) + 1) * 2", at).evaluate(), equalTo(10.0));
        assertThat(new SearchSkills.Expression("'a' + 'b'", at).evaluate(), equalTo("ab"));
        assertThrows(SearchSkills.SkillFailed.class, () -> new SearchSkills.Expression("1 +", at).evaluate());
    }

    @Test
    void skillsRunAfterTheSkillsWhoseOutputsTheyRead() {
        Map<String, Object> embed = Map.of("name", "embed", "context", "/document/pages/*",
                "inputs", List.of(Map.of("name", "text", "source", "/document/pages/*")),
                "outputs", List.of(Map.of("name", "embedding", "targetName", "vector")));
        Map<String, Object> split = Map.of("name", "split", "context", "/document",
                "inputs", List.of(Map.of("name", "text", "source", "/document/content")),
                "outputs", List.of(Map.of("name", "textItems", "targetName", "pages")));
        assertThat(SearchSkills.ordered(List.of(embed, split)).stream().map(skill -> skill.get("name")).toList(),
                contains("split", "embed"));
    }

    @Test
    void htmlIsReadAsItsText() {
        assertThat(SearchIndexerSources.stripHtml("<html><head><style>p {}</style></head><body><p>A &amp; B</p>"
                + "<script>x()</script></body></html>"), equalTo("A & B"));
    }
}
