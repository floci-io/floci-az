package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchOData.Params;
import io.floci.az.services.search.SearchSolrSchema.Layout;
import io.floci.az.services.search.SearchSolrSchema.Suggester;
import io.floci.az.services.search.SearchSolrSchema.TextField;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Suggestions and autocomplete: {@code Documents_Suggest*} and {@code Documents_Autocomplete*} of the data-plane spec
 * ({@code searchindex.json}), run by the Solr sidecar on the fields {@link SearchSolrSchema} gives each source field of
 * the index's suggester.
 *
 * <pre>
 *   GET  /indexes('{index}')/docs/search.suggest?search=...&amp;suggesterName=...
 *   POST /indexes('{index}')/docs/search.post.suggest          (a SuggestRequest body)
 *   GET  /indexes('{index}')/docs/search.autocomplete?search=...&amp;suggesterName=...
 *   POST /indexes('{index}')/docs/search.post.autocomplete     (an AutocompleteRequest body)
 * </pre>
 *
 * <p>A suggestion matches the query's terms as consecutive terms of a source field, each the start of a term, as
 * Microsoft Learn describes {@code analyzingInfixMatching}: "quick br" matches "quick brown" and "quick bread". Its
 * {@code @search.text} is the whole value of the first source field, in the suggester's order, that matched, with the
 * matching terms marked when the request sets the highlight tags; the document carries its key, or the fields
 * {@code select} names.
 *
 * <p>Autocomplete completes the query's last term from the terms of the source fields, as written and lower-cased, in
 * alphabetical order, as recorded: {@code oneTerm} the term alone, {@code twoTerms} the term and the one after it, and
 * {@code oneTermWithContext} the last two terms of the query as a pair of the text. {@code queryPlusText} is the query
 * with the completion in place of what it completes, the completion marked by the highlight tags when they are set.
 *
 * <p>{@code fuzzy} also matches a last term one edit (a substitution, insertion, deletion or swap) away from the
 * query's, as a whole term: Azure's edit distance is 1, but how it applies the distance to the start of a term is not
 * documented, and the recordings show that it does not complete "mod" with "motel". Synonym maps do not apply.
 */
@ApplicationScoped
public class SearchSuggest {

    private static final String DOCS = "docs";
    private static final String SUGGEST_GET = "search.suggest";
    private static final String SUGGEST_POST = "search.post.suggest";
    private static final String AUTOCOMPLETE_GET = "search.autocomplete";
    private static final String AUTOCOMPLETE_POST = "search.post.autocomplete";
    private static final Set<String> OPERATIONS = Set.of(SUGGEST_GET, SUGGEST_POST, AUTOCOMPLETE_GET,
            AUTOCOMPLETE_POST);

    /** The spec: {@code top} "must be a value between 1 and 100. The default is 5." */
    static final int DEFAULT_TOP = 5;
    static final int MAX_TOP = 100;
    /** The spec: the search text of a suggestion "must be at least 1 character, and no more than 100 characters". */
    static final int MAX_SUGGEST_TEXT = 100;
    /** The longest term of a term field: Lucene's standard tokenizer splits a longer token. */
    static final int MAX_TERM = 255;

    private static final String STRING = "Edm.String";
    private static final String BOOLEAN = "Edm.Boolean";
    private static final String INT32 = "Edm.Int32";
    private static final String DOUBLE = "Edm.Double";
    private static final String ONE_TERM = "oneTerm";
    private static final String TWO_TERMS = "twoTerms";
    private static final String ONE_TERM_WITH_CONTEXT = "oneTermWithContext";

    /**
     * What the highlighter marks a suggestion with when the request sets no tags, to tell which source field matched:
     * private-use characters, which no text of a document is expected to hold, taken out again.
     */
    private static final String MARK_PRE = "";
    private static final String MARK_POST = "";

    /** A term of the query, as the standard tokenizer reads one: letters and digits, with inner apostrophes. */
    private static final Pattern TERM = Pattern.compile("[\\p{L}\\p{N}_]+(?:['’][\\p{L}\\p{N}_]+)*");

    private static final Map<String, String> SUGGEST_TYPES = Map.ofEntries(
            Map.entry("search", STRING), Map.entry("suggesterName", STRING), Map.entry("filter", STRING),
            Map.entry("fuzzy", BOOLEAN), Map.entry("highlightPreTag", STRING), Map.entry("highlightPostTag", STRING),
            Map.entry("minimumCoverage", DOUBLE), Map.entry("orderby", STRING), Map.entry("searchFields", STRING),
            Map.entry("select", STRING), Map.entry("top", INT32));
    private static final Map<String, String> SUGGEST_GET_PARAMETERS = Map.ofEntries(
            Map.entry("search", "search"), Map.entry("suggesterName", "suggesterName"), Map.entry("$filter", "filter"),
            Map.entry("fuzzy", "fuzzy"), Map.entry("highlightPreTag", "highlightPreTag"),
            Map.entry("highlightPostTag", "highlightPostTag"), Map.entry("minimumCoverage", "minimumCoverage"),
            Map.entry("$orderby", "orderby"), Map.entry("searchFields", "searchFields"), Map.entry("$select", "select"),
            Map.entry("$top", "top"));
    private static final Map<String, String> AUTOCOMPLETE_TYPES = Map.ofEntries(
            Map.entry("search", STRING), Map.entry("suggesterName", STRING), Map.entry("autocompleteMode", STRING),
            Map.entry("filter", STRING), Map.entry("fuzzy", BOOLEAN), Map.entry("highlightPreTag", STRING),
            Map.entry("highlightPostTag", STRING), Map.entry("minimumCoverage", DOUBLE),
            Map.entry("searchFields", STRING), Map.entry("top", INT32));
    private static final Map<String, String> AUTOCOMPLETE_GET_PARAMETERS = Map.ofEntries(
            Map.entry("search", "search"), Map.entry("suggesterName", "suggesterName"),
            Map.entry("autocompleteMode", "autocompleteMode"), Map.entry("$filter", "filter"),
            Map.entry("fuzzy", "fuzzy"), Map.entry("highlightPreTag", "highlightPreTag"),
            Map.entry("highlightPostTag", "highlightPostTag"), Map.entry("minimumCoverage", "minimumCoverage"),
            Map.entry("searchFields", "searchFields"), Map.entry("$top", "top"));
    private static final Map<String, List<String>> AUTOCOMPLETE_ENUMS = Map.of(
            "autocompleteMode", List.of(ONE_TERM, TWO_TERMS, ONE_TERM_WITH_CONTEXT));

    /**
     * What suggest and autocomplete share, read and checked from the request.
     *
     * @param search  the search text
     * @param fields  the source fields searched
     * @param filters the Solr filters: the documents themselves, and the request's filter
     * @param refs    the parameters the filters refer to
     * @param top     how many results
     * @param tags    the highlight tags, opening then closing, or empty when the request sets none
     * @param fuzzy   whether the last term may be one edit away
     */
    record Common(String search, List<TextField> fields, List<Object> filters, Params refs, int top,
                  List<String> tags, boolean fuzzy) {
    }

    /**
     * What an autocomplete asks Solr.
     *
     * @param field   the prefix of the Solr fields faceted: {@link SearchSolrSchema#TERMS_PREFIX} or
     *                {@link SearchSolrSchema#SHINGLES_PREFIX}
     * @param prefix  the start every completion has, lower-cased, when not fuzzy
     * @param pattern the pattern every completion matches, when fuzzy; empty otherwise
     * @param before  the query's text before what the completion replaces
     */
    record Completion(String field, String prefix, String pattern, String before) {
    }

    private final SearchIndexes indexes;
    private final SearchDocuments documents;
    private final SearchIndexSync sync;
    private final SearchQueries queries;

    @Inject
    public SearchSuggest(SearchIndexes indexes, SearchDocuments documents, SearchIndexSync sync,
                         SearchQueries queries) {
        this.indexes = indexes;
        this.documents = documents;
        this.sync = sync;
        this.queries = queries;
    }

    /** Whether the path after the index is a suggest or autocomplete operation, in its GET or POST form. */
    static boolean addresses(List<String> rest) {
        return rest.size() == 2 && DOCS.equalsIgnoreCase(rest.getFirst())
                && OPERATIONS.contains(rest.get(1).toLowerCase(Locale.ROOT));
    }

    /** Serves a suggest or autocomplete request on {@code index}; {@link #addresses} said the path is one. */
    public Response handle(AzureRequest req, String cloud, String service, String index, List<String> rest) {
        String operation = rest.get(1).toLowerCase(Locale.ROOT);
        boolean post = SUGGEST_POST.equals(operation) || AUTOCOMPLETE_POST.equals(operation);
        boolean autocomplete = AUTOCOMPLETE_GET.equals(operation) || AUTOCOMPLETE_POST.equals(operation);
        if (!req.method().toUpperCase(Locale.ROOT).equals(post ? "POST" : "GET")) {
            return SearchErrors.methodNotAllowed();
        }
        try {
            Map<String, Object> request = autocomplete
                    ? SearchQueries.read(req, post, AUTOCOMPLETE_TYPES, AUTOCOMPLETE_GET_PARAMETERS, AUTOCOMPLETE_ENUMS)
                    : SearchQueries.read(req, post, SUGGEST_TYPES, SUGGEST_GET_PARAMETERS, Map.of());
            return sync.locked(cloud, service, index, () -> {
                Map<String, Object> definition = indexes.find(cloud, service, index)
                        .orElseThrow(() -> new Refused(SearchErrors.indexNotFound(service, index)));
                return autocomplete ? autocomplete(request, definition, cloud, service, index)
                        : suggest(request, definition, cloud, service, index);
            });
        } catch (Refused refused) {
            return refused.response();
        }
    }

    // ── Suggest ──────────────────────────────────────────────────────────────

    private Response suggest(Map<String, Object> request, Map<String, Object> definition, String cloud,
                             String service, String index) {
        Layout layout = SearchSolrSchema.layout(definition);
        Common common = common(request, definition, layout);
        if (common.search().isEmpty() || common.search().length() > MAX_SUGGEST_TEXT) {
            throw new Refused(SearchErrors.invalid("The search text of a suggestion must be 1 to " + MAX_SUGGEST_TEXT
                    + " characters long."));
        }
        List<Map<String, Object>> fields = SearchDocuments.fields(definition);
        Optional<Map<String, Object>> selection = SearchDocuments.selection(
                request.get("select") instanceof String select ? select : keyName(fields), fields);
        Optional<String> sort = SearchOrderBy.sort((String) request.get("orderby"), definition, layout);
        List<String> words = words(common.search());

        List<Map<String, Object>> value = new ArrayList<>();
        if (!words.isEmpty()) {
            JsonNode answer = queries.select(cloud, service, index, definition, suggestParams(common, words, sort));
            List<String> keys = new ArrayList<>();
            answer.path("response").path("docs").forEach(doc -> keys.add(doc.path(SearchSolrSchema.KEY).asString()));
            Map<String, Map<String, Object>> stored = documents.stored(cloud, service, index, keys);
            for (String key : keys) {
                Map<String, Object> document = stored.get(key);
                if (document == null) {
                    // Deleted after Solr caught up; the next query no longer finds it.
                    continue;
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("@search.text", suggestionText(answer.path("highlighting").path(key), common, document));
                result.putAll(SearchDocuments.project(document, fields, selection));
                value.add(result);
            }
        }
        return answer(request, value);
    }

    /** The Solr parameters of a suggestion: the query over the source fields, the filters, the order, the marks. */
    static List<Map.Entry<String, String>> suggestParams(Common common, List<String> words, Optional<String> sort) {
        List<String> clauses = new ArrayList<>();
        List<Map.Entry<String, String>> params = new ArrayList<>();
        for (TextField field : common.fields()) {
            String near = "azf" + clauses.size();
            clauses.add(suggestClause(field, words, common.fuzzy(), near));
            fuzzyPhrase(field, words, common.fuzzy()).ifPresent(phrase -> params.add(SearchQueries.param(near, phrase)));
        }
        params.add(SearchQueries.param("azq", String.join(" OR ", clauses)));
        sort.ifPresent(order -> params.add(SearchQueries.param("sort", order)));
        params.add(SearchQueries.param("fl", SearchSolrSchema.KEY + ",score"));
        params.add(SearchQueries.param("start", "0"));
        params.add(SearchQueries.param("rows", Integer.toString(common.top())));
        params.add(SearchQueries.param("hl", "true"));
        params.add(SearchQueries.param("hl.method", "unified"));
        params.add(SearchQueries.param("hl.fl", String.join(",", common.fields().stream()
                .map(field -> SearchSolrSchema.SUGGEST_PREFIX + field.solrName()).toList())));
        // A fuzzy term is matched on the term field, and marked in the n-gram field all the same.
        params.add(SearchQueries.param("hl.requireFieldMatch", "false"));
        // Each term marked on its own, as Azure marks a search's terms, not a phrase's terms as one span.
        params.add(SearchQueries.param("hl.weightMatches", "false"));
        params.add(SearchQueries.param("hl.bs.type", "WHOLE"));
        params.add(SearchQueries.param("hl.fragsize", "0"));
        params.add(SearchQueries.param("hl.snippets", "1"));
        params.add(SearchQueries.param("hl.defaultSummary", "false"));
        params.add(SearchQueries.param("hl.tag.pre", common.tags().isEmpty() ? MARK_PRE : common.tags().getFirst()));
        params.add(SearchQueries.param("hl.tag.post", common.tags().isEmpty() ? MARK_POST : common.tags().getLast()));
        params.addAll(common.refs().entries());
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("query", "{!lucene v=$azq}");
        json.put("filter", List.copyOf(common.filters()));
        params.add(SearchQueries.param("json", SearchQueries.json(json, null)));
        return List.copyOf(params);
    }

    /**
     * The classic-syntax query of one source field: the words as a phrase on its n-gram field, so they match
     * consecutive terms, each the start of one; when fuzzy, also the phrase of {@link #fuzzyPhrase}, read from the
     * parameter {@code near}, with the words but the last as a phrase on the n-gram field, for the highlighter to
     * find the field that matched.
     */
    static String suggestClause(TextField field, List<String> words, boolean fuzzy, String near) {
        String ngrams = SearchSolrSchema.SUGGEST_PREFIX + field.solrName() + ":";
        String exact = "(" + ngrams + phrase(words) + ")";
        if (!fuzzy || fuzzyPhrase(field, words, true).isEmpty()) {
            return exact;
        }
        String nested = "_query_:\"{!complexphrase inOrder=true v=$" + near + "}\"";
        return exact + " OR (" + (words.size() == 1 ? nested
                : ngrams + phrase(words.subList(0, words.size() - 1)) + " AND " + nested) + ")";
    }

    /**
     * The fuzzy match of one source field, on its term field: consecutive terms, each earlier one starting with its
     * word and the last one edit away from the last word. The words are split as the term field splits its text, so
     * punctuation is no edit; empty when no word is left.
     */
    static Optional<String> fuzzyPhrase(TextField field, List<String> words, boolean fuzzy) {
        List<String> terms = new ArrayList<>();
        Matcher found = TERM.matcher(String.join(" ", words).toLowerCase(Locale.ROOT));
        while (found.find()) {
            terms.add(found.group());
        }
        if (!fuzzy || terms.isEmpty()) {
            return Optional.empty();
        }
        List<String> parts = new ArrayList<>();
        for (String term : terms.subList(0, terms.size() - 1)) {
            parts.add(term + "*");
        }
        parts.add(terms.getLast() + "~1");
        String target = SearchSolrSchema.TERMS_PREFIX + field.solrName() + ":";
        return Optional.of(parts.size() == 1 ? target + parts.getFirst()
                : target + "\"" + String.join(" ", parts) + "\"");
    }

    /**
     * The text of a suggestion: the marked whole value of the first source field that matched, in the suggester's
     * order; else, for a match the highlighter could not mark, the value of the first source field that has one.
     */
    private static String suggestionText(JsonNode highlights, Common common, Map<String, Object> document) {
        for (TextField field : common.fields()) {
            JsonNode snippets = highlights.path(SearchSolrSchema.SUGGEST_PREFIX + field.solrName());
            if (snippets.isArray() && !snippets.isEmpty()) {
                String snippet = snippets.get(0).asString();
                return !common.tags().isEmpty() ? snippet : snippet.replace(MARK_PRE, "").replace(MARK_POST, "");
            }
        }
        for (TextField field : common.fields()) {
            Optional<String> text = firstValue(document, field.path());
            if (text.isPresent()) {
                return text.get();
            }
        }
        return "";
    }

    // ── Autocomplete ─────────────────────────────────────────────────────────

    private Response autocomplete(Map<String, Object> request, Map<String, Object> definition, String cloud,
                                  String service, String index) {
        Layout layout = SearchSolrSchema.layout(definition);
        Common common = common(request, definition, layout);
        String mode = request.get("autocompleteMode") instanceof String sent ? AUTOCOMPLETE_ENUMS
                .get("autocompleteMode").stream().filter(sent::equalsIgnoreCase).findFirst().orElse(ONE_TERM)
                : ONE_TERM;
        Optional<Completion> completion = completion(common.search(), mode, common.fuzzy());
        List<Map<String, Object>> value = new ArrayList<>();
        if (completion.isPresent()) {
            JsonNode answer = queries.select(cloud, service, index, definition,
                    autocompleteParams(common, completion.get()));
            JsonNode counts = answer.path("facet_counts").path("facet_fields");
            TreeSet<String> completed = new TreeSet<>();
            for (TextField field : common.fields()) {
                JsonNode buckets = counts.path(completion.get().field() + field.solrName());
                // Term and count by turns.
                for (int i = 0; i + 1 < buckets.size(); i += 2) {
                    if (buckets.get(i + 1).asLong() > 0) {
                        completed.add(buckets.get(i).asString());
                    }
                }
            }
            for (String text : completed.stream().limit(common.top()).toList()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("text", text);
                item.put("queryPlusText", completion.get().before() + (common.tags().isEmpty() ? text
                        : common.tags().getFirst() + text + common.tags().getLast()));
                value.add(item);
            }
        }
        return answer(request, value);
    }

    /**
     * What a query completes: the last term ({@code oneTerm}), the last term and the one after it
     * ({@code twoTerms}), or the last two terms as a pair ({@code oneTermWithContext}; with only one term, the term
     * alone). Empty for a query with no term, or whose last term is longer than a term of the index can be: the
     * standard tokenizer splits a token at {@value #MAX_TERM} characters, so nothing completes it, and the fuzzy
     * pattern, which grows with the square of the term's length, is never built for it.
     */
    static Optional<Completion> completion(String search, String mode, boolean fuzzy) {
        List<int[]> spans = new ArrayList<>();
        Matcher term = TERM.matcher(search);
        while (term.find()) {
            spans.add(new int[]{term.start(), term.end()});
        }
        if (spans.isEmpty()) {
            return Optional.empty();
        }
        int[] lastSpan = spans.getLast();
        if (lastSpan[1] - lastSpan[0] > MAX_TERM) {
            return Optional.empty();
        }
        String last = search.substring(lastSpan[0], lastSpan[1]).toLowerCase(Locale.ROOT);
        if (ONE_TERM_WITH_CONTEXT.equals(mode) && spans.size() > 1) {
            int[] previous = spans.get(spans.size() - 2);
            if (previous[1] - previous[0] > MAX_TERM) {
                return Optional.empty();
            }
            String context = search.substring(previous[0], previous[1]).toLowerCase(Locale.ROOT) + " ";
            return Optional.of(new Completion(SearchSolrSchema.SHINGLES_PREFIX, context + last,
                    fuzzy ? Pattern.quote(context) + termPattern(last, false) : "",
                    search.substring(0, previous[0])));
        }
        boolean pairs = TWO_TERMS.equals(mode);
        return Optional.of(new Completion(pairs ? SearchSolrSchema.SHINGLES_PREFIX : SearchSolrSchema.TERMS_PREFIX,
                last, fuzzy ? termPattern(last, pairs) : "", search.substring(0, lastSpan[0])));
    }

    /**
     * The pattern of a completed term when fuzzy: one that starts with {@code term}, or one edit away from it as a
     * whole; followed by a space and the next term when {@code pair}.
     */
    static String termPattern(String term, boolean pair) {
        List<String> edits = new ArrayList<>();
        String any = "[^ ]";
        for (int i = 0; i <= term.length(); i++) {
            String head = Pattern.quote(term.substring(0, i));
            if (i < term.length()) {
                String tail = Pattern.quote(term.substring(i + 1));
                edits.add(head + any + tail);
                if (term.length() > 1) {
                    edits.add(head + tail);
                }
                if (i + 1 < term.length()) {
                    edits.add(head + Pattern.quote("" + term.charAt(i + 1) + term.charAt(i))
                            + Pattern.quote(term.substring(i + 2)));
                }
            }
            edits.add(head + any + Pattern.quote(term.substring(i)));
        }
        String next = pair ? " [^ ]+" : "";
        return "(?:" + Pattern.quote(term) + "[^ ]*" + next + "|(?:" + String.join("|", edits) + ")" + next + ")";
    }

    /** The Solr parameters of an autocomplete: no rows, the filters, and a facet of each source field's terms. */
    static List<Map.Entry<String, String>> autocompleteParams(Common common, Completion completion) {
        List<Map.Entry<String, String>> params = new ArrayList<>();
        params.add(SearchQueries.param("rows", "0"));
        params.add(SearchQueries.param("facet", "true"));
        for (TextField field : common.fields()) {
            params.add(SearchQueries.param("facet.field", completion.field() + field.solrName()));
        }
        // Terms in index order are alphabetical, as Azure answers them; enum reads the terms, not uninverted values.
        params.add(SearchQueries.param("facet.method", "enum"));
        params.add(SearchQueries.param("facet.sort", "index"));
        params.add(SearchQueries.param("facet.mincount", "1"));
        params.add(SearchQueries.param("facet.limit", Integer.toString(common.top())));
        if (common.fuzzy()) {
            params.add(SearchQueries.param("facet.matches", completion.pattern()));
        } else {
            params.add(SearchQueries.param("facet.prefix", completion.prefix()));
        }
        params.add(SearchQueries.param("json.nl", "flat"));
        params.addAll(common.refs().entries());
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("query", "*:*");
        json.put("filter", List.copyOf(common.filters()));
        params.add(SearchQueries.param("json", SearchQueries.json(json, null)));
        return List.copyOf(params);
    }

    // ── Reading the request ──────────────────────────────────────────────────

    /** Reads and checks what suggest and autocomplete share. */
    static Common common(Map<String, Object> request, Map<String, Object> definition, Layout layout) {
        Suggester suggester = suggester(request, definition);
        if (!(request.get("search") instanceof String search)) {
            throw new Refused(SearchErrors.error(400, "MissingRequiredParameter",
                    "The 'search' parameter must be specified in the request.\r\nParameter name: search"));
        }
        int top = request.get("top") instanceof Integer sent ? sent : DEFAULT_TOP;
        if (top < 1 || top > MAX_TOP) {
            throw new Refused(SearchErrors.invalid("The value of 'top' must be between 1 and " + MAX_TOP + "."));
        }
        if (request.get("minimumCoverage") instanceof Number coverage
                && (coverage.doubleValue() < 0 || coverage.doubleValue() > 100)) {
            throw new Refused(SearchErrors.invalid("The value of 'minimumCoverage' must be between 0 and 100."));
        }
        Object pre = request.get("highlightPreTag");
        Object post = request.get("highlightPostTag");
        if ((pre == null) != (post == null)) {
            throw new Refused(SearchErrors.invalid(
                    "'highlightPreTag' and 'highlightPostTag' must be set together."));
        }
        List<TextField> fields = searchFields((String) request.get("searchFields"), suggester, definition);

        Params refs = new Params();
        List<Object> filters = new ArrayList<>();
        filters.add(SearchSolrSchema.DEPTH + ":0");
        if (request.get("filter") instanceof String filter && !filter.isBlank()) {
            List<TextField> searchable = layout.textFields();
            filters.add(SearchFilter.translate(filter, definition, layout,
                    (text, searchFields, queryType, searchMode, sink) -> SearchQueries.textQuery(text, searchFields,
                            queryType, searchMode, definition, searchable, sink), refs).query());
        }
        List<String> tags = pre == null ? List.of() : List.of((String) pre, (String) post);
        return new Common(search, fields, filters, refs, top, tags, Boolean.TRUE.equals(request.get("fuzzy")));
    }

    /** The suggester the request names, with Azure's recorded refusals of a missing and an unknown name. */
    private static Suggester suggester(Map<String, Object> request, Map<String, Object> definition) {
        String name = request.get("suggesterName") instanceof String sent ? sent : "";
        if (name.isEmpty()) {
            String message = "Cannot find fields enabled for suggestions. Please provide a value for 'suggesterName'"
                    + " in the query.";
            throw new Refused(SearchErrors.error(400, "MissingRequiredParameter",
                    message + "\r\nParameter name: suggestions", "MissingSuggesterName", message));
        }
        return SearchSolrSchema.suggesters(definition).stream()
                .filter(suggester -> suggester.name().equals(name)).findFirst()
                .orElseThrow(() -> {
                    String message = "The specified suggester name '" + name
                            + "' does not exist in this index definition.";
                    return new Refused(SearchErrors.error(400, "MissingRequiredParameter",
                            message + "\r\nParameter name: name", "MissingSuggesterName", message));
                });
    }

    /**
     * The source fields {@code searchFields} names, in its order, or all of the suggester's. The spec: "Target fields
     * must be included in the specified suggester." The words of the refusal are floci-az's.
     */
    private static List<TextField> searchFields(String names, Suggester suggester, Map<String, Object> definition) {
        if (names == null || names.isBlank()) {
            return suggester.fields();
        }
        List<TextField> chosen = new ArrayList<>();
        for (String path : Arrays.stream(names.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList()) {
            if (SearchQueries.fieldAt(SearchDocuments.fields(definition), path) == null) {
                throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "Invalid expression: Could not find"
                        + " a property named '" + path + "' on type 'search.document'.\r\nParameter name:"
                        + " searchFields"));
            }
            TextField field = suggester.fields().stream().filter(source -> source.path().equals(path)).findFirst()
                    .orElseThrow(() -> new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "Invalid expression:"
                            + " '" + path + "' is not a source field of suggester '" + suggester.name() + "'. Only"
                            + " the suggester's source fields can be used in searchFields.\r\nParameter name:"
                            + " searchFields")));
            if (!chosen.contains(field)) {
                chosen.add(field);
            }
        }
        return chosen;
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    /** The answer of both operations: the results, after the coverage when the request set a minimum. */
    private static Response answer(Map<String, Object> request, List<Map<String, Object>> value) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (request.get("minimumCoverage") != null) {
            body.put("@search.coverage", 100.0);
        }
        body.put("value", value);
        return SearchErrors.json(200, body).build();
    }

    /** The words of a query, as whitespace separates them. */
    static List<String> words(String search) {
        String trimmed = search.trim();
        return trimmed.isEmpty() ? List.of() : List.of(trimmed.split("\\s+"));
    }

    /** The words as a quoted phrase of the classic syntax, in which only a quote and a backslash need escaping. */
    private static String phrase(List<String> words) {
        return "\"" + String.join(" ", words).replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String keyName(List<Map<String, Object>> fields) {
        return fields.stream().filter(field -> Boolean.TRUE.equals(field.get("key")))
                .map(field -> (String) field.get("name")).findFirst().orElse("");
    }

    /** The first string value at a field path of a document, inside complex collections too. */
    private static Optional<String> firstValue(Object value, String path) {
        Object current = value;
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (current instanceof List<?> list) {
                String rest = String.join("/", Arrays.asList(parts).subList(i, parts.length));
                return list.stream().map(item -> firstValue(item, rest)).flatMap(Optional::stream).findFirst();
            }
            current = current instanceof Map<?, ?> map ? map.get(parts[i]) : null;
        }
        return current instanceof String text ? Optional.of(text) : Optional.empty();
    }
}
