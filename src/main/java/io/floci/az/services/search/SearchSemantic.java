package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The semantic ranker: reranking the best matches of a query, with captions and answers, as {@code queryType: semantic}
 * or a {@code semanticQuery} asks. Pure functions; {@link SearchQueries} runs the query it reranks.
 *
 * <p>Azure's ranker is a language model; floci-az's is a deterministic stand-in that measures how much of the query
 * each document's prioritized fields hold, so a document that answers the question ranks above one that only shares a
 * word. What it keeps from Azure is the shape the recordings show: the first {@value #RERANKED} matches are reranked
 * and the rest dropped; each carries {@code @search.rerankerScore}, between 0 and 4; captions are passages of the
 * content fields, with the best sentence marked; answers are the passages that hold most of the query, scored
 * between 0 and 1, kept above their threshold.
 */
final class SearchSemantic {

    /** How many of the query's best matches the ranker reranks: the rest are not answered. */
    static final int RERANKED = 50;
    /** The highest reranker score. */
    static final double MAX_RERANKER_SCORE = 4;
    /**
     * The least {@code semanticMaxWaitInMilliseconds} Azure takes. The specs (2026-04-01 and 2026-10-01) give a
     * {@code minimum} of 700, but Azure refuses 700 with "needs to be larger than 750", as recorded in .NET
     * {@code SemanticSearchTests.SemanticMaxWaitOutOfRangeThrows} (api-version 2026-10-01):
     * https://github.com/Azure/azure-sdk-assets/blob/net/search/Azure.Search.Documents_8d072f6f7c/net/sdk/search/Azure.Search.Documents/tests/SessionRecords/SemanticSearchTests/SemanticMaxWaitOutOfRangeThrows.json
     */
    static final int MIN_MAX_WAIT = 750;
    /** The most answers a request may ask for. */
    static final int MAX_ANSWERS = 10;
    /** The longest caption, in characters, cut at a sentence end where one is near. */
    static final int CAPTION_LENGTH = 300;

    private static final String MARK_PRE = "<em>";
    private static final String MARK_POST = "</em>";
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern SENTENCE = Pattern.compile("[^.!?]+(?:[.!?]+|$)");
    private static final Pattern ANSWERS = Pattern.compile(
            "extractive(?:\\|(?:count-(\\d+))?(?:,?threshold-([0-9]*\\.?[0-9]+))?)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAPTIONS = Pattern.compile("extractive(?:\\|highlight-(true|false))?",
            Pattern.CASE_INSENSITIVE);
    /** Words too common to say whether a passage answers a question. */
    private static final Set<String> STOP_WORDS = Set.of("a", "an", "and", "any", "are", "as", "at", "be", "by",
            "can", "do", "does", "for", "from", "has", "have", "how", "i", "in", "is", "it", "its", "me", "most", "my",
            "of", "on", "or", "s", "that", "the", "their", "there", "these", "this", "to", "was", "what", "when",
            "where", "which", "who", "why", "with");

    /**
     * The prioritized fields of a semantic configuration.
     *
     * @param title    the title field, or null
     * @param content  the content fields, most important first
     * @param keywords the keyword fields
     */
    record Fields(String title, List<String> content, List<String> keywords) {
    }

    /**
     * A semantic request, read and checked.
     *
     * @param query          the text the ranker measures: {@code semanticQuery}, else {@code search}
     * @param fields         the configuration's prioritized fields
     * @param captions       whether captions are asked for
     * @param highlight      whether captions mark their best sentence
     * @param answers        how many answers are asked for, 0 for none
     * @param threshold      the least score an answer must reach
     * @param debug          whether each document carries its semantic debug information
     */
    record Request(String query, Fields fields, boolean captions, boolean highlight, int answers, double threshold,
                   boolean debug) {
    }

    /**
     * A reranked document.
     *
     * @param key      its key
     * @param score    its score from the query that found it, which Azure answers unchanged
     * @param reranker its reranker score
     * @param captions its captions, when asked for
     * @param debug    its semantic debug information, when asked for
     */
    record Reranked(String key, double score, Double reranker, List<Map<String, Object>> captions,
                    Map<String, Object> debug) {
    }

    /**
     * The ranker's answer: the documents best first, and the answers, when asked for.
     *
     * @param documents the reranked documents
     * @param answers   the answers, best first
     */
    record Result(List<Reranked> documents, List<Map<String, Object>> answers) {
    }

    private SearchSemantic() {
    }

    // ── Reading the request ──────────────────────────────────────────────────

    /** Whether a request asks for the semantic ranker: {@code queryType: semantic}, or a {@code semanticQuery}. */
    static boolean asked(Map<String, Object> request) {
        return "semantic".equalsIgnoreCase(String.valueOf(request.get("queryType")))
                || request.get("semanticQuery") instanceof String text && !text.isBlank();
    }

    /**
     * The semantic request, checked as Azure checks it: the service must have semantic ranking on, the wait must be
     * long enough, and the configuration must exist.
     */
    static Request read(Map<String, Object> request, Map<String, Object> definition, boolean enabled) {
        if (!enabled) {
            String message = "Semantic search is not enabled for this service.";
            throw new Refused(SearchErrors.error(400, "FeatureNotSupportedInService", message
                    + "\r\nParameter name: queryType", "SemanticQueriesNotAvailable", message));
        }
        if (request.get("orderby") instanceof String orderby && !orderby.isBlank()) {
            // Learn: an orderby "results in an HTTP 400 error if you apply semantic ranking over ordered results".
            // Unrecorded: the words are floci-az's.
            throw new Refused(SearchErrors.invalid("Sorting with 'orderby' is not supported with semantic ranking,"
                    + " which orders the results by their reranker score.\r\nParameter name: orderby"));
        }
        if (request.get("semanticMaxWaitInMilliseconds") instanceof Integer wait && wait < MIN_MAX_WAIT) {
            String message = "The 'semanticMaxWaitInMilliseconds' parameter needs to be larger than " + MIN_MAX_WAIT
                    + ".";
            throw new Refused(SearchErrors.error(400, "InvalidRequestParameter", message
                    + "\r\nParameter name: semanticMaxWaitInMilliseconds", "ParameterValueOutOfRange", message));
        }
        Fields fields = fields(definition, (String) request.get("semanticConfiguration"));
        String query = request.get("semanticQuery") instanceof String text && !text.isBlank() ? text
                : request.get("search") instanceof String text ? text : "";

        boolean captions = false;
        boolean highlight = true;
        if (request.get("captions") instanceof String sent && !"none".equalsIgnoreCase(sent)) {
            Matcher matcher = CAPTIONS.matcher(sent.trim());
            if (!matcher.matches()) {
                throw invalid("captions", "The 'captions' parameter must be 'none' or 'extractive', with an optional"
                        + " '|highlight-true' or '|highlight-false'.");
            }
            captions = true;
            highlight = matcher.group(1) == null || Boolean.parseBoolean(matcher.group(1));
        }
        int answers = 0;
        double threshold = 0.7;
        if (request.get("answers") instanceof String sent && !"none".equalsIgnoreCase(sent)) {
            Matcher matcher = ANSWERS.matcher(sent.trim());
            if (!matcher.matches()) {
                throw invalid("answers", "The 'answers' parameter must be 'none' or 'extractive', with an optional"
                        + " '|count-<number>' and 'threshold-<number>'.");
            }
            answers = matcher.group(1) == null ? 1 : count(matcher.group(1));
            if (answers < 1 || answers > MAX_ANSWERS) {
                throw invalid("answers", "The answer count must be between 1 and 10.");
            }
            if (matcher.group(2) != null) {
                threshold = Double.parseDouble(matcher.group(2));
            }
        }
        Set<String> debug = SearchQueries.debugModes(request);
        return new Request(query, fields, captions, highlight, answers, threshold,
                debug.contains("semantic") || debug.contains("all"));
    }

    /** The prioritized fields of the named configuration, or of the index's default when none is named. */
    static Fields fields(Map<String, Object> definition, String name) {
        Map<String, Object> semantic = definition.get("semantic") instanceof Map<?, ?> map ? SearchVectors.cast(map)
                : Map.of();
        String wanted = name != null && !name.isBlank() ? name
                : semantic.get("defaultConfiguration") instanceof String fallback ? fallback : null;
        List<?> configurations = semantic.get("configurations") instanceof List<?> list ? list : List.of();
        if (wanted == null) {
            if (configurations.size() == 1 && configurations.getFirst() instanceof Map<?, ?> only) {
                // One configuration and no default: Azure uses it.
                return prioritized(SearchVectors.cast(only), definition);
            }
            throw invalid("semanticConfiguration", "The request needs a 'semanticConfiguration', as the index has no"
                    + " default semantic configuration.");
        }
        for (Object item : configurations) {
            if (item instanceof Map<?, ?> map && wanted.equals(map.get("name"))) {
                return prioritized(SearchVectors.cast(map), definition);
            }
        }
        throw invalid("semanticConfiguration", "The semantic configuration '" + wanted + "' does not exist in the"
                + " index.");
    }

    /**
     * The configuration's fields, less those a search never answers ({@code retrievable: false}, or under such a
     * field): their text would otherwise come back in captions, answers and debug information.
     */
    private static Fields prioritized(Map<String, Object> configuration, Map<String, Object> definition) {
        Map<String, Object> prioritized = configuration.get("prioritizedFields") instanceof Map<?, ?> map
                ? SearchVectors.cast(map) : Map.of();
        String title = prioritized.get("titleField") instanceof Map<?, ?> field
                && field.get("fieldName") instanceof String named && retrievable(definition, named) ? named : null;
        return new Fields(title, names(prioritized.get("prioritizedContentFields"), definition),
                names(prioritized.get("prioritizedKeywordsFields"), definition));
    }

    private static List<String> names(Object sent, Map<String, Object> definition) {
        List<String> names = new ArrayList<>();
        if (sent instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> field && field.get("fieldName") instanceof String named
                        && retrievable(definition, named)) {
                    names.add(named);
                }
            }
        }
        return names;
    }

    /** Whether no field on the path, {@code address/city}, is {@code retrievable: false}. */
    static boolean retrievable(Map<String, Object> definition, String path) {
        Object fields = definition.get("fields");
        for (String name : path.split("/")) {
            Map<?, ?> found = null;
            if (fields instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> field && name.equals(field.get("name"))) {
                        found = field;
                        break;
                    }
                }
            }
            if (found == null) {
                return true;
            }
            if (Boolean.FALSE.equals(found.get("retrievable"))) {
                return false;
            }
            fields = found.get("fields");
        }
        return true;
    }

    /** An answer count, any number of digits: one too large to read is out of range too. */
    private static int count(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private static Refused invalid(String parameter, String message) {
        return new Refused(SearchErrors.error(400, "InvalidRequestParameter", message + "\r\nParameter name: "
                + parameter, "InvalidSemanticRequest", message));
    }

    // ── Reranking ────────────────────────────────────────────────────────────

    /**
     * Reranks the documents a query found, in the order it found them, each with its score and stored form. A
     * request with no query text keeps the order and has no reranker scores to give: every document scores 0.
     */
    static Result rerank(Request request, List<String> keys, List<Double> scores,
                         Map<String, Map<String, Object>> stored) {
        Set<String> terms = terms(request.query());
        // Learn: "Supplying * or an empty string results in no semantic ranking being applied to the query."
        boolean ranked = !request.query().isBlank() && !"*".equals(request.query().strip());
        List<Reranked> documents = new ArrayList<>();
        List<Map<String, Object>> answers = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            Map<String, Object> document = stored.get(keys.get(i));
            if (document == null) {
                continue;
            }
            String title = text(document, request.fields().title() == null ? List.of()
                    : List.of(request.fields().title()), " ");
            String content = text(document, request.fields().content(), " ");
            String keywords = text(document, request.fields().keywords(), "\r\n");
            double reranker = MAX_RERANKER_SCORE * (0.25 * coverage(terms, title) + 0.5 * coverage(terms, content)
                    + 0.25 * coverage(terms, keywords));
            String passage = passage(content);
            // The caption marks the best sentence of its passage; an answer may come from anywhere in the content.
            String best = bestSentence(passage, terms);
            String answer = bestSentence(content, terms);
            List<Map<String, Object>> captions = null;
            if (request.captions() && !passage.isEmpty()) {
                Map<String, Object> caption = new LinkedHashMap<>();
                caption.put("text", passage);
                caption.put("highlights", request.highlight() ? marked(passage, best) : null);
                captions = List.of(caption);
            }
            Map<String, Object> debug = null;
            if (request.debug()) {
                debug = debug(request.fields(), title, content, keywords);
            }
            documents.add(new Reranked(keys.get(i), scores.get(i), ranked ? Math.round(reranker * 1e6) / 1e6 : null,
                    captions, debug));
            if (ranked && request.answers() > 0 && answer != null) {
                double score = Math.round(coverage(terms, answer) * 1000) / 1000.0;
                if (score >= request.threshold()) {
                    Map<String, Object> found = new LinkedHashMap<>();
                    found.put("key", keys.get(i));
                    found.put("text", answer);
                    found.put("highlights", MARK_PRE + answer + MARK_POST);
                    found.put("score", score);
                    answers.add(found);
                }
            }
        }
        // Stable: documents the ranker scores the same keep the query's order.
        if (ranked) {
            documents.sort(Comparator.comparingDouble(Reranked::reranker).reversed());
        }
        answers.sort(Comparator.comparingDouble((Map<String, Object> answer) -> (Double) answer.get("score"))
                .reversed());
        return new Result(List.copyOf(documents), List.copyOf(answers.subList(0,
                Math.min(answers.size(), request.answers()))));
    }

    /** The words of a query that say what it asks: lower-cased, without the most common words. */
    static Set<String> terms(String query) {
        Set<String> terms = new LinkedHashSet<>();
        Matcher matcher = WORD.matcher(query.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            if (!STOP_WORDS.contains(matcher.group())) {
                terms.add(matcher.group());
            }
        }
        return terms;
    }

    /** The share of the terms a text holds, 0 when there are no terms. */
    static double coverage(Set<String> terms, String text) {
        if (terms.isEmpty() || text.isEmpty()) {
            return 0;
        }
        Set<String> words = new HashSet<>();
        Matcher matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            words.add(matcher.group());
        }
        return terms.stream().filter(words::contains).count() / (double) terms.size();
    }

    /** The values of fields of a stored document, strings and collections of strings, joined. */
    private static String text(Map<String, Object> document, List<String> fields, String separator) {
        List<String> parts = new ArrayList<>();
        for (String field : fields) {
            Object value = value(document, field);
            if (value instanceof String text && !text.isBlank()) {
                parts.add(text);
            } else if (value instanceof List<?> list) {
                list.stream().filter(String.class::isInstance).map(String.class::cast).forEach(parts::add);
            }
        }
        return String.join(separator, parts);
    }

    /** A field's value by its path, {@code address/city} for a sub-field. */
    private static Object value(Map<String, Object> document, String path) {
        Object current = document;
        for (String part : path.split("/")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(part);
        }
        return current;
    }

    /** The start of the content, cut at the end of a sentence near {@value #CAPTION_LENGTH} characters. */
    static String passage(String content) {
        String text = content.strip();
        if (text.length() <= CAPTION_LENGTH) {
            return text;
        }
        int end = Math.max(text.lastIndexOf(". ", CAPTION_LENGTH), Math.max(text.lastIndexOf("! ", CAPTION_LENGTH),
                text.lastIndexOf("? ", CAPTION_LENGTH)));
        return end > 0 ? text.substring(0, end + 1) : text.substring(0, CAPTION_LENGTH);
    }

    /** The sentence of a passage that holds most of the terms, or null when none holds any. */
    static String bestSentence(String passage, Set<String> terms) {
        String best = null;
        double most = 0;
        Matcher matcher = SENTENCE.matcher(passage);
        while (matcher.find()) {
            String sentence = matcher.group().strip();
            double covered = coverage(terms, sentence);
            if (covered > most) {
                most = covered;
                best = sentence;
            }
        }
        return best;
    }

    /** The passage with its best sentence marked, or the empty string, as Azure answers, when there is none. */
    private static String marked(String passage, String best) {
        if (best == null) {
            return "";
        }
        int at = passage.indexOf(best);
        return passage.substring(0, at) + MARK_PRE + best + MARK_POST + passage.substring(at + best.length());
    }

    /** The {@code semantic} part of {@code @search.documentDebugInfo}, in the recorded shape. */
    private static Map<String, Object> debug(Fields fields, String title, String content, String keywords) {
        Map<String, Object> semantic = new LinkedHashMap<>();
        semantic.put("titleField", fields.title() == null ? null : used(fields.title()));
        semantic.put("contentFields", fields.content().stream().map(SearchSemantic::used).toList());
        semantic.put("keywordFields", fields.keywords().stream().map(SearchSemantic::used).toList());
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("title", title);
        input.put("content", content);
        input.put("keywords", keywords);
        semantic.put("rerankerInput", input);
        return semantic;
    }

    private static Map<String, Object> used(String name) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("state", "used");
        return field;
    }
}
