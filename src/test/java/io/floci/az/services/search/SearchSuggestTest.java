package io.floci.az.services.search;

import io.floci.az.services.search.SearchOData.Params;
import io.floci.az.services.search.SearchSolrSchema.TextField;
import io.floci.az.services.search.SearchSuggest.Common;
import io.floci.az.services.search.SearchSuggest.Completion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** How suggest and autocomplete requests become Solr queries: plain functions, no Solr needed. */
@DisplayName("Azure AI Search: suggest and autocomplete requests")
class SearchSuggestTest {

    private static final TextField NAME = new TextField("address/name", "address.name", false, "standard.lucene",
            "standard.lucene", null);

    @Test
    void aSuggestionIsAPhraseOnTheNGramFieldAndFuzzyAddsConsecutiveTermsTheLastOneEditAway() {
        assertThat(SearchSuggest.suggestClause(NAME, List.of("quick", "br"), false, "azf0"),
                equalTo("(_sg_address.name:\"quick br\")"));
        assertThat(SearchSuggest.suggestClause(NAME, List.of("quick", "br"), true, "azf0"),
                equalTo("(_sg_address.name:\"quick br\") OR (_sg_address.name:\"quick\" AND"
                        + " _query_:\"{!complexphrase inOrder=true v=$azf0}\")"));
        assertThat(SearchSuggest.suggestClause(NAME, List.of("hitel"), true, "azf0"),
                equalTo("(_sg_address.name:\"hitel\") OR (_query_:\"{!complexphrase inOrder=true v=$azf0}\")"));
        assertThat(SearchSuggest.fuzzyPhrase(NAME, List.of("Quick", "br"), true).orElseThrow(),
                equalTo("_ac_address.name:\"quick* br~1\""));
        assertThat(SearchSuggest.fuzzyPhrase(NAME, List.of("Hitel"), true).orElseThrow(),
                equalTo("_ac_address.name:hitel~1"));
        assertThat(SearchSuggest.fuzzyPhrase(NAME, List.of("Hitel"), false).isPresent(), equalTo(false));
    }

    @Test
    void theUsersTextCannotLeaveThePhraseOrTheFuzzyTerms() {
        assertThat(SearchSuggest.suggestClause(NAME, List.of("a\"b", "c\\"), false, "azf0"),
                equalTo("(_sg_address.name:\"a\\\"b c\\\\\")"));
        // Split as the term field splits text: punctuation is no edit, and no syntax reaches the parser.
        assertThat(SearchSuggest.fuzzyPhrase(NAME, List.of("x:(y)*", "seaside,"), true).orElseThrow(),
                equalTo("_ac_address.name:\"x* y* seaside~1\""));
        assertThat(SearchSuggest.fuzzyPhrase(NAME, List.of("?!", "\"~"), true).isPresent(), equalTo(false));
        assertThat(SearchSuggest.suggestClause(NAME, List.of("?!"), true, "azf0"),
                equalTo("(_sg_address.name:\"?!\")"));
    }

    @Test
    void eachModeCompletesItsPartOfTheQuery() {
        assertThat(SearchSuggest.completion("very Po", "oneTerm", false).orElseThrow(),
                equalTo(new Completion("_ac_", "po", "", "very ")));
        assertThat(SearchSuggest.completion("very Po", "oneTerm", true).orElseThrow().pattern(),
                equalTo(SearchSuggest.termPattern("po", false)));
        assertThat(SearchSuggest.completion("very po", "twoTerms", false).orElseThrow().field(), equalTo("_ac2_"));
        Completion context = SearchSuggest.completion("looking for very po", "oneTermWithContext", false)
                .orElseThrow();
        assertThat(context.field(), equalTo("_ac2_"));
        assertThat(context.prefix(), equalTo("very po"));
        assertThat(context.before(), equalTo("looking for "));
        // With one term there is no context: the term alone is completed.
        assertThat(SearchSuggest.completion("po", "oneTermWithContext", false).orElseThrow().field(),
                equalTo("_ac_"));
        assertThat(SearchSuggest.completion("  ?! ", "oneTerm", false).isPresent(), equalTo(false));
        // A term longer than the index can hold completes to nothing, and its fuzzy pattern is never built.
        String longest = "a".repeat(SearchSuggest.MAX_TERM);
        assertThat(SearchSuggest.completion("x " + longest, "oneTerm", true).isPresent(), equalTo(true));
        assertThat(SearchSuggest.completion("x " + longest + "a", "oneTerm", true).isPresent(), equalTo(false));
        assertThat(SearchSuggest.completion(longest + "a po", "oneTermWithContext", true).isPresent(),
                equalTo(false));
    }

    @Test
    void aFuzzyCompletionStartsWithTheTermOrIsOneEditAwayFromItWhole() {
        Pattern term = Pattern.compile(SearchSuggest.termPattern("mod", false));
        for (String completed : List.of("mod", "modern", "model", "mud", "mo", "md", "omd", "mdo", "mode", "smod")) {
            assertThat(completed, term.matcher(completed).matches(), equalTo(true));
        }
        for (String other : List.of("motel", "made", "m", "modern stay")) {
            assertThat(other, term.matcher(other).matches(), equalTo(false));
        }
        Pattern pair = Pattern.compile(SearchSuggest.termPattern("mod", true));
        for (String completed : List.of("modern stay", "mud room")) {
            assertThat(completed, pair.matcher(completed).matches(), equalTo(true));
        }
        for (String other : List.of("modern", "motel room", "modern stay now")) {
            assertThat(other, pair.matcher(other).matches(), equalTo(false));
        }
        // A pattern character in the term is the character itself.
        assertThat(Pattern.compile(SearchSuggest.termPattern("a.", false)).matcher("ab").matches(), equalTo(true));
        assertThat(Pattern.compile(SearchSuggest.termPattern("a.", false)).matcher("xyz").matches(), equalTo(false));
    }

    @Test
    void theHighlighterMarksWithTheRequestsTagsOrItsOwnWhenTheRequestSetsNone() {
        Common tagged = new Common("sea", List.of(NAME), List.of(), new Params(), 5, List.of("<b>", "</b>"), false);
        assertThat(tag(tagged, "hl.tag.pre"), equalTo("<b>"));
        assertThat(tag(tagged, "hl.tag.post"), equalTo("</b>"));
        Common plain = new Common("sea", List.of(NAME), List.of(), new Params(), 5, List.of(), false);
        assertThat(tag(plain, "hl.tag.pre"), not(equalTo("<b>")));
        assertThat(tag(plain, "hl.tag.pre").isEmpty(), equalTo(false));
    }

    private static String tag(Common common, String name) {
        return SearchSuggest.suggestParams(common, List.of("sea"), Optional.empty()).stream()
                .filter(param -> param.getKey().equals(name)).map(Map.Entry::getValue).findFirst().orElseThrow();
    }
}
