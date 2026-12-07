package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchSolrSchema.Layout;
import io.floci.az.services.search.SearchSolrSchema.VectorField;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Vector queries: reading {@code vectorQueries}, the score of a vector match, and how several ranked lists become one.
 * Pure functions; {@link SearchQueries} runs the lists on Solr.
 *
 * <p>The scores and the fusion are those the SDK recordings show (recomputed from their vectors): a cosine match
 * scores {@code 1 / (2 - cosine)}, Learn's {@code 1 / (1 + cosine distance)}. One ranked list answers those scores;
 * two or more, each field of each vector query and the text query, are fused by Reciprocal Rank Fusion: a document
 * scores {@code weight / (60 + rank)} in each list it is in, rank counted from 0, summed. No recording uses the other
 * metrics, and Learn gives no formula for them: euclidean and hamming score {@code 1 / (1 + distance)}, and a dot
 * product the cosine formula, which equals cosine's on vectors of unit length, continued as the product above 1.
 */
final class SearchVectors {

    /** The constant of Reciprocal Rank Fusion, as Learn gives it and the recordings show. */
    static final int RRF_K = 60;
    /** How many nearest neighbours a vector query returns when it sets no {@code k}: a page's worth. */
    static final int DEFAULT_K = SearchQueries.DEFAULT_PAGE;
    /** How many matches of the text query go into the fusion of a hybrid query (Learn: 1,000). */
    static final int TEXT_RECALL = 1000;

    static final String PRE_FILTER = "preFilter";
    static final String POST_FILTER = "postFilter";
    static final String STRICT_POST_FILTER = "strictPostFilter";
    /** The first preview api-version whose spec lists {@code strictPostFilter}. */
    private static final LocalDate STRICT_POST_FILTER_SINCE = LocalDate.of(2025, 8, 1);

    private static final List<String> KINDS = List.of("vector", SearchVectorizer.TEXT, SearchVectorizer.IMAGE_URL,
            SearchVectorizer.IMAGE_BINARY);

    /**
     * A vector query, read and checked.
     *
     * @param kind           {@code vector}, {@code text}, {@code imageUrl} or {@code imageBinary}
     * @param fields         the vector fields it searches, each a ranked list of its own
     * @param k              how many nearest neighbours each field answers
     * @param vector         the vector of a {@code vector} query, or null
     * @param input          what a vectorizer embeds for the other kinds, or null
     * @param weight         what its ranks weigh in the fusion
     * @param exhaustive     whether to compare every vector rather than walk the HNSW graph
     * @param filterOverride the filter that replaces the request's for this query, or null
     * @param threshold      the least a match must reach, or null
     */
    record VectorQuery(String kind, List<VectorField> fields, int k, List<Number> vector,
                       SearchVectorizer.Input input, double weight, boolean exhaustive, String filterOverride,
                       Threshold threshold) {
    }

    /**
     * A threshold of a vector query.
     *
     * @param kind  {@code vectorSimilarity}: on the metric's own value (cosine and dot product at least it, distances
     *              at most it); {@code searchScore}: on the score
     * @param value the bound
     */
    record Threshold(String kind, double value) {

        boolean passes(Match match, String metric) {
            if ("searchScore".equals(kind)) {
                return match.score() >= value;
            }
            return distance(metric) ? match.similarity() <= value : match.similarity() >= value;
        }
    }

    /**
     * A document a ranked list found.
     *
     * @param key        its key
     * @param score      its score in the list
     * @param similarity the metric's own value: the cosine, the dot product, or the distance
     */
    record Match(String key, double score, double similarity) {
    }

    /**
     * A ranked list of a query: the text query ({@code field} null) or one field of a vector query.
     *
     * @param field   the vector field's path, or null for the text query
     * @param matches its matches, best first
     * @param weight  what its ranks weigh
     */
    record Ranked(String field, List<Match> matches, double weight) {
    }

    /**
     * A document of the fused result.
     *
     * @param key   its key
     * @param score its score: the list's own when there is one list, else the sum of its reciprocal ranks
     */
    record Fused(String key, double score) {
    }

    private SearchVectors() {
    }

    // ── Reading the request ──────────────────────────────────────────────────

    /** The vector queries of a request, each checked against the index's vector fields. */
    static List<VectorQuery> read(List<?> sent, Layout layout) {
        List<VectorQuery> queries = new ArrayList<>();
        for (Object item : sent) {
            if (!(item instanceof Map<?, ?> map)) {
                throw invalid("Every entry of 'vectorQueries' must be a vector query.");
            }
            queries.add(query(cast(map), layout));
        }
        return queries;
    }

    private static VectorQuery query(Map<String, Object> sent, Layout layout) {
        if (!(sent.get("kind") instanceof String kind) || !KINDS.contains(kind)) {
            throw invalid("A vector query needs a 'kind' of " + String.join(", ", KINDS) + ".");
        }
        if (!(sent.get("fields") instanceof String names) || names.isBlank()) {
            throw invalid("A vector query needs 'fields', the vector fields it searches.");
        }
        List<VectorField> fields = new ArrayList<>();
        for (String path : Arrays.stream(names.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList()) {
            VectorField field = layout.vectorField(path).orElseThrow(() -> invalid("The field '" + path
                    + "' in the vector field list is not a vector field of the index."));
            if (!fields.contains(field)) {
                fields.add(field);
            }
        }
        if (fields.isEmpty()) {
            throw invalid("A vector query needs 'fields', the vector fields it searches.");
        }
        int k = DEFAULT_K;
        if (sent.get("k") != null) {
            if (!(sent.get("k") instanceof Integer value) || value < 1) {
                throw invalid("The 'k' of a vector query must be a whole number of at least 1.");
            }
            k = value;
        }
        double weight = 1;
        if (sent.get("weight") != null) {
            if (!(sent.get("weight") instanceof Number value) || !(value.doubleValue() > 0)
                    || !Double.isFinite(value.doubleValue())) {
                throw invalid("The 'weight' of a vector query must be a number larger than zero.");
            }
            weight = value.doubleValue();
        }
        if (sent.get("oversampling") != null
                && (!(sent.get("oversampling") instanceof Number value) || !(value.doubleValue() >= 1)
                || !Double.isFinite(value.doubleValue()))) {
            throw invalid("The 'oversampling' of a vector query must be a number of at least 1.");
        }
        if (sent.get("exhaustive") != null && !(sent.get("exhaustive") instanceof Boolean)) {
            throw new Refused(SearchErrors.cannotConvert(sent.get("exhaustive"), "Edm.Boolean"));
        }
        if (sent.get("filterOverride") != null && !(sent.get("filterOverride") instanceof String)) {
            throw new Refused(SearchErrors.cannotConvert(sent.get("filterOverride"), "Edm.String"));
        }
        List<Number> vector = null;
        SearchVectorizer.Input input = null;
        switch (kind) {
            case "vector" -> vector = vector(sent.get("vector"), fields);
            case SearchVectorizer.TEXT -> input = new SearchVectorizer.Input(kind, required(sent, "text"));
            case SearchVectorizer.IMAGE_URL -> input = new SearchVectorizer.Input(kind, required(sent, "url"));
            default -> input = new SearchVectorizer.Input(kind, required(sent, "base64Image"));
        }
        if (sent.get("oversampling") != null) {
            for (VectorField field : fields) {
                if (!field.rescored()) {
                    // The REST reference: "only permitted when a compression method is used on the underlying vector
                    // field", and "only when 'rerankWithOriginalVectors' is true". Unrecorded: the words are
                    // floci-az's.
                    throw invalid("The 'oversampling' of a vector query needs every field it searches to have a"
                            + " compression that rescores with the original vectors; the field '" + field.path()
                            + "' has none.");
                }
            }
        }
        return new VectorQuery(kind, List.copyOf(fields), k, vector, input, weight,
                Boolean.TRUE.equals(sent.get("exhaustive")), (String) sent.get("filterOverride"),
                threshold(sent.get("threshold")));
    }

    private static String required(Map<String, Object> sent, String property) {
        if (!(sent.get(property) instanceof String value) || value.isEmpty()) {
            throw invalid("A vector query of kind '" + sent.get("kind") + "' needs '" + property + "'.");
        }
        return value;
    }

    /** The numbers of a {@code vector} query, as many as each searched field holds. */
    private static List<Number> vector(Object sent, List<VectorField> fields) {
        if (!(sent instanceof List<?> list) || list.isEmpty()) {
            throw invalid("A vector query of kind 'vector' needs 'vector', a list of numbers.");
        }
        List<Number> numbers = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                throw invalid("The 'vector' of a vector query must hold finite numbers only.");
            }
            numbers.add(number);
        }
        for (VectorField field : fields) {
            int length = packed(field) ? field.dimensions() / Byte.SIZE : field.dimensions();
            if (numbers.size() != length) {
                throw invalid("The vector query's vector has " + numbers.size() + " dimensions, but the field '"
                        + field.path() + "' has " + length + ".");
            }
            refuseOutOfRange(numbers, field);
        }
        return List.copyOf(numbers);
    }

    /** The largest magnitude a floating-point vector element holds: a float's, a half's (65504), or a double's. */
    static double largest(String element) {
        return switch (element) {
            case "Edm.Single" -> Float.MAX_VALUE;
            case "Edm.Half" -> 65504;
            default -> Double.MAX_VALUE;
        };
    }

    /** Refuses a value the field's whole-number elements cannot hold: a fraction, or one outside their range. */
    private static void refuseOutOfRange(List<Number> numbers, VectorField field) {
        long min;
        long max;
        switch (field.element()) {
            case "Edm.SByte" -> {
                min = Byte.MIN_VALUE;
                max = Byte.MAX_VALUE;
            }
            case "Edm.Int16" -> {
                min = Short.MIN_VALUE;
                max = Short.MAX_VALUE;
            }
            case "Edm.Byte" -> {
                min = 0;
                max = 255;
            }
            default -> {
                double limit = largest(field.element());
                for (Number number : numbers) {
                    if (Math.abs(number.doubleValue()) > limit) {
                        throw invalid("The vector query's vector holds " + number + ", which the field '"
                                + field.path() + "' of " + field.element() + " cannot hold: it takes numbers from -"
                                + limit + " to " + limit + ".");
                    }
                }
                return;
            }
        }
        for (Number number : numbers) {
            double value = number.doubleValue();
            if (value != Math.rint(value) || value < min || value > max) {
                throw invalid("The vector query's vector holds " + number + ", which the field '" + field.path()
                        + "' of " + field.element() + " cannot hold: it takes whole numbers from " + min + " to "
                        + max + ".");
            }
        }
    }

    /**
     * Whether an api-version serves {@code strictPostFilter}: a {@code yyyy-MM-dd-preview} version, the suffix in any
     * case, whose date is real and no earlier than {@code 2025-08-01}.
     */
    static boolean servesStrictPostFilter(String apiVersion) {
        if (apiVersion == null) {
            return false;
        }
        String version = apiVersion.toLowerCase(Locale.ROOT);
        if (!version.matches("\\d{4}-\\d{2}-\\d{2}-preview")) {
            return false;
        }
        try {
            return !LocalDate.parse(version.substring(0, 10)).isBefore(STRICT_POST_FILTER_SINCE);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static Threshold threshold(Object sent) {
        if (sent == null) {
            return null;
        }
        if (!(sent instanceof Map<?, ?> map) || !(map.get("kind") instanceof String kind)
                || !List.of("vectorSimilarity", "searchScore").contains(kind)
                || !(map.get("value") instanceof Number value) || !Double.isFinite(value.doubleValue())) {
            throw invalid("A vector query's 'threshold' needs a 'kind' of vectorSimilarity or searchScore and a"
                    + " numeric 'value'.");
        }
        return new Threshold(kind, value.doubleValue());
    }

    /**
     * The {@code vectorFilterMode} of a request, {@code preFilter} by default. {@code strictPostFilter} is a preview
     * mode: the preview specs list it from {@code 2025-08-01-preview}, and Learn ("Filters in vector queries") says to
     * use it "with the latest preview version". A stable api-version refuses it: {@code 2026-04-01}, whose spec lists
     * it, as recorded (Java {@code vectorSearchWithStrictPostFilterMode}), and {@code 2026-10-01}, whose spec does
     * not. It filters the global top {@code k}; an index here is one Solr collection, a single shard, so that is what
     * {@code postFilter} does too, and the two are served alike.
     */
    static String filterMode(Object sent, String apiVersion) {
        if (sent == null) {
            return PRE_FILTER;
        }
        String mode = (String) sent;
        if (STRICT_POST_FILTER.equalsIgnoreCase(mode) && servesStrictPostFilter(apiVersion)) {
            return POST_FILTER;
        }
        if (STRICT_POST_FILTER.equalsIgnoreCase(mode)) {
            String message = "The selected filter mode 'StrictPostFilter' is not supported in this API version.";
            throw new Refused(SearchErrors.error(400, "InvalidRequestParameter", message
                    + "\r\nParameter name: vectorFilterMode", "InvalidVectorQuery", message));
        }
        return POST_FILTER.equalsIgnoreCase(mode) ? POST_FILTER : PRE_FILTER;
    }

    /**
     * A vector query Azure refuses: {@code InvalidRequestParameter}, with an {@code InvalidVectorQuery} detail, as
     * the recorded refusal of a filter mode is. The words of each reason are floci-az's.
     */
    static Refused invalid(String message) {
        return new Refused(SearchErrors.error(400, "InvalidRequestParameter", message
                + "\r\nParameter name: vectorQueries", "InvalidVectorQuery", message));
    }

    // ── Scores ───────────────────────────────────────────────────────────────

    /** Whether a metric's own value is a distance, smaller for closer vectors. */
    static boolean distance(String metric) {
        return SearchSolrSchema.EUCLIDEAN.equals(metric) || SearchSolrSchema.HAMMING.equals(metric);
    }

    /** A packed-bit field, whose vectors hold eight dimensions to a byte. */
    static boolean packed(VectorField field) {
        return "Edm.Byte".equals(field.element());
    }

    /**
     * The metric's own value from Lucene's score of a match, which Lucene derives from it: cosine
     * {@code (1 + cos) / 2}, euclidean {@code 1 / (1 + d²)}, maximum inner product {@code 1 + dot} or
     * {@code 1 / (1 - dot)} below zero.
     */
    static double similarityFromLucene(String metric, double lucene) {
        return switch (metric) {
            case SearchSolrSchema.EUCLIDEAN -> Math.sqrt(Math.max(0, 1 / lucene - 1));
            case SearchSolrSchema.DOT_PRODUCT -> lucene < 1 ? 1 - 1 / lucene : lucene - 1;
            default -> 2 * lucene - 1;
        };
    }

    /** Azure's score of a match from the metric's own value. */
    static double score(String metric, double similarity) {
        return switch (metric) {
            case SearchSolrSchema.EUCLIDEAN, SearchSolrSchema.HAMMING -> 1 / (1 + similarity);
            case SearchSolrSchema.DOT_PRODUCT -> similarity <= 1 ? 1 / (2 - similarity) : similarity;
            default -> 1 / (2 - similarity);
        };
    }

    /** The metric's own value between a query vector and a stored one, compared exactly. */
    static double similarity(String metric, List<Number> query, List<Number> stored) {
        if (SearchSolrSchema.HAMMING.equals(metric)) {
            int bits = 0;
            for (int i = 0; i < query.size(); i++) {
                bits += Integer.bitCount((query.get(i).intValue() ^ stored.get(i).intValue()) & 0xff);
            }
            return bits;
        }
        double dot = 0;
        double queryNorm = 0;
        double storedNorm = 0;
        double squares = 0;
        for (int i = 0; i < query.size(); i++) {
            double a = query.get(i).doubleValue();
            double b = stored.get(i).doubleValue();
            dot += a * b;
            queryNorm += a * a;
            storedNorm += b * b;
            squares += (a - b) * (a - b);
        }
        return switch (metric) {
            case SearchSolrSchema.EUCLIDEAN -> Math.sqrt(squares);
            case SearchSolrSchema.DOT_PRODUCT -> dot;
            default -> queryNorm == 0 || storedNorm == 0 ? 0 : dot / Math.sqrt(queryNorm * storedNorm);
        };
    }

    /**
     * The {@code k} nearest of the stored vectors, compared exactly: for a field Solr does not hold, and for an
     * exhaustive query.
     */
    static List<Match> nearest(VectorField field, List<Number> query, Map<String, List<Number>> stored, int k) {
        Nearest nearest = new Nearest(field, query, k);
        stored.forEach(nearest::offer);
        return nearest.matches();
    }

    /**
     * The {@code k} nearest vectors seen so far, kept in a heap of {@code k}: vectors are offered one at a time, so
     * a search over many documents holds no more than {@code k} matches. Matches that score the same keep the order
     * they were offered in.
     */
    static final class Nearest {
        private record Seen(Match match, long order) {
        }

        private static final Comparator<Seen> WORST_FIRST = Comparator.<Seen>comparingDouble(seen -> seen.match()
                .score()).thenComparing(Comparator.comparingLong(Seen::order).reversed());

        private final VectorField field;
        private final List<Number> query;
        private final int k;
        private final PriorityQueue<Seen> kept;
        private long offered;

        Nearest(VectorField field, List<Number> query, int k) {
            this.field = field;
            this.query = query;
            this.k = k;
            this.kept = new PriorityQueue<>(Math.min(k, 1024) + 1, WORST_FIRST);
        }

        /** Compares one stored vector; one of another length (the field changed meanwhile) is skipped. */
        void offer(String key, List<Number> stored) {
            if (stored.size() != query.size()) {
                return;
            }
            double similarity = similarity(field.metric(), query, stored);
            kept.add(new Seen(new Match(key, score(field.metric(), similarity), similarity), offered++));
            if (kept.size() > k) {
                kept.poll();
            }
        }

        /** The kept matches, best first. */
        List<Match> matches() {
            List<Seen> best = new ArrayList<>(kept);
            best.sort(WORST_FIRST.reversed());
            return best.stream().map(Seen::match).toList();
        }
    }

    /** The matches that reach a threshold, or all of them when there is none. */
    static List<Match> above(List<Match> matches, Threshold threshold, String metric) {
        if (threshold == null) {
            return matches;
        }
        return matches.stream().filter(match -> threshold.passes(match, metric)).toList();
    }

    // ── Fusion ───────────────────────────────────────────────────────────────

    /**
     * One result from the ranked lists: a single list as it is, several by Reciprocal Rank Fusion. Documents that
     * score the same keep the order in which the lists first found them.
     */
    static List<Fused> fuse(List<Ranked> lists) {
        if (lists.size() == 1) {
            return lists.getFirst().matches().stream().map(match -> new Fused(match.key(), match.score())).toList();
        }
        Map<String, Double> scores = new LinkedHashMap<>();
        for (Ranked list : lists) {
            for (int rank = 0; rank < list.matches().size(); rank++) {
                scores.merge(list.matches().get(rank).key(), list.weight() / (RRF_K + rank), Double::sum);
            }
        }
        List<Fused> fused = new ArrayList<>(scores.entrySet().stream()
                .map(entry -> new Fused(entry.getKey(), entry.getValue())).toList());
        fused.sort(Comparator.comparingDouble(Fused::score).reversed());
        return fused;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
