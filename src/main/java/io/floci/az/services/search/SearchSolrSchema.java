package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import io.floci.az.core.XmlBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * How an index of Azure AI Search is laid out in its Solr collection. Pure functions: the collection's name, its
 * Schema API commands, and the Solr document for a stored one.
 *
 * <p>Solr holds what queries need and nothing else; the documents stay in floci-az's storage, which answers every hit.
 * The document key is {@code _key_}, a name no Azure field can take (they begin with a letter). Each searchable string
 * field, a sub-field of a complex one included, is a Solr text field of the same name, with {@code /} written as
 * {@code .}, so the full Lucene syntax's {@code field:term} needs no translation. A field under a complex collection
 * holds the values of every element.
 *
 * <p>Each filterable, sortable or facetable field also has a value field, {@code _v_} and its Solr name: the value
 * itself, with docValues, of the matching Solr type (a string passed through the field's normalizer). Filters,
 * sorting and facets use only these. Each element of a complex collection is also a child document, so a lambda
 * ({@code rooms/any(r: r/type eq 'Suite' and r/price lt 100)}) tests both conditions on the same element: a child
 * holds the value fields of its own element, {@code _scope_} (its collection's path) and {@code _depth_} (1 for an
 * element of a top-level collection, 2 below that). A document itself has depth 0, and every query keeps to those.
 * The document also holds the values of every element, for facets.
 *
 * <p>Azure's analyzers are Lucene's, so each maps to the same Lucene analyzer class or factory chain. A language
 * analyzer the Solr image lacks, and a Microsoft one without a Lucene twin, fall back to the standard analyzer. A
 * custom analyzer of the index is written out as Solr factories ({@link SearchAnalysis}). A field with a synonym map
 * gets a query analyzer with a synonym filter reading the map's rules, a file in the collection's configset; when its
 * analyzer is a Lucene class with no written-out chain, its synonyms are not applied.
 *
 * <p>Each source field of the index's suggester has three more fields, filled from its text field by copy fields: an
 * edge n-gram field for suggestions ({@code _sg_}), where a term of the query matches the start of a term of the
 * text, and two fields to facet for autocomplete, its terms ({@code _ac_}) and its pairs of consecutive terms
 * ({@code _ac2_}). The n-gram field reads the text with the field's own analyzer, the autocomplete fields with the
 * standard tokenizer and lower-casing alone, so they complete whole words as written, stopwords included. None of
 * them applies synonyms.
 *
 * <p>Each vector field outside a complex collection is a Solr dense vector field, {@code _vec_} and its Solr name,
 * with its dimensions and the similarity of its profile's {@code hnsw} algorithm, as Solr's HNSW graph.
 * {@code Edm.SByte} elements are byte vectors; the other types are floats. Solr holds no field of an
 * {@code exhaustiveKnn} algorithm (its flat format answers no k-nearest-neighbour query) and no {@code hamming}
 * field of packed bits (Lucene has no such similarity): their queries compare the stored vectors exactly.
 */
final class SearchSolrSchema {

    /** Raised when this mapping changes, so collections built by an older one are rebuilt. */
    static final int MAPPING_VERSION = 5;
    /** The Solr field that holds the document key. */
    static final String KEY = "_key_";
    /** How deep a Solr document sits: 0 for an Azure document, 1 for an element of its complex collections. */
    static final String DEPTH = "_depth_";
    /** The Azure path of the complex collection a child document is an element of. */
    static final String SCOPE = "_scope_";
    /**
     * The Solr names of the value fields that hold {@code NaN} in a document or child. A {@code NaN} is a value, so
     * {@code eq null} does not find it, but it compares with nothing, so its value field leaves it out.
     */
    static final String NAN = "_nan_";
    /** The prefix of a value field, which no Azure field name can take. */
    static final String VALUE_PREFIX = "_v_";
    /** The prefix under which child documents are nested in a Solr update. */
    private static final String CHILD_PREFIX = "_n_";
    /** The prefix of a suggester source field's edge n-gram field, which suggestions search. */
    static final String SUGGEST_PREFIX = "_sg_";
    /** The prefix of a suggester source field's term field, which {@code oneTerm} autocomplete facets. */
    static final String TERMS_PREFIX = "_ac_";
    /** The prefix of a suggester source field's two-term field, which the other autocomplete modes facet. */
    static final String SHINGLES_PREFIX = "_ac2_";
    /** The prefix of a vector field, which no Azure field name can take. */
    static final String VECTOR_PREFIX = "_vec_";
    /** The longest start of a term a suggestion matches; a longer query term matches only the whole term. */
    static final int MAX_GRAM = 25;
    private static final String TERMS_TYPE = "ac_terms";
    private static final String SHINGLES_TYPE = "ac_shingles";
    /** The configset each collection's own configset is copied from. */
    static final String BASE_CONFIG_SET = "floci-az-search";

    private static final String STANDARD = "standard.lucene";
    private static final String STRING = "Edm.String";
    private static final String COMPLEX = "Edm.ComplexType";
    private static final String COMPLEX_COLLECTION = "Collection(Edm.ComplexType)";
    /** The similarity metric of a vector profile's algorithm when it names none. */
    static final String COSINE = "cosine";
    static final String EUCLIDEAN = "euclidean";
    static final String DOT_PRODUCT = "dotProduct";
    static final String HAMMING = "hamming";
    private static final String LUCENE = "org.apache.lucene.analysis.";
    private static final String STANDARD_CLASS = LUCENE + "standard.StandardAnalyzer";
    private static final String CLASSIC_SIMILARITY = "#Microsoft.Azure.Search.ClassicSimilarity";
    private static final double DEFAULT_K1 = 1.2;
    private static final double DEFAULT_B = 0.75;

    /**
     * The Lucene analyzer of each language, by the code in Azure's analyzer names. Polish and the Chinese smartcn
     * analyzer are not in the Solr image: Polish falls back to the standard analyzer, Chinese to Lucene's CJK one.
     */
    private static final Map<String, String> LANGUAGES = Map.ofEntries(
            Map.entry("ar", "ar.ArabicAnalyzer"), Map.entry("hy", "hy.ArmenianAnalyzer"),
            Map.entry("eu", "eu.BasqueAnalyzer"), Map.entry("bg", "bg.BulgarianAnalyzer"),
            Map.entry("bn", "bn.BengaliAnalyzer"), Map.entry("ca", "ca.CatalanAnalyzer"),
            Map.entry("zh-hans", "cjk.CJKAnalyzer"), Map.entry("zh-hant", "cjk.CJKAnalyzer"),
            Map.entry("cs", "cz.CzechAnalyzer"), Map.entry("da", "da.DanishAnalyzer"),
            Map.entry("nl", "nl.DutchAnalyzer"), Map.entry("en", "en.EnglishAnalyzer"),
            Map.entry("et", "et.EstonianAnalyzer"), Map.entry("fi", "fi.FinnishAnalyzer"),
            Map.entry("fr", "fr.FrenchAnalyzer"), Map.entry("gl", "gl.GalicianAnalyzer"),
            Map.entry("de", "de.GermanAnalyzer"), Map.entry("el", "el.GreekAnalyzer"),
            Map.entry("hi", "hi.HindiAnalyzer"), Map.entry("hu", "hu.HungarianAnalyzer"),
            Map.entry("id", "id.IndonesianAnalyzer"), Map.entry("ga", "ga.IrishAnalyzer"),
            Map.entry("it", "it.ItalianAnalyzer"), Map.entry("ja", "ja.JapaneseAnalyzer"),
            Map.entry("ko", "ko.KoreanAnalyzer"), Map.entry("lv", "lv.LatvianAnalyzer"),
            Map.entry("lt", "lt.LithuanianAnalyzer"), Map.entry("no", "no.NorwegianAnalyzer"),
            Map.entry("nb", "no.NorwegianAnalyzer"), Map.entry("fa", "fa.PersianAnalyzer"),
            Map.entry("pt-br", "br.BrazilianAnalyzer"), Map.entry("pt-pt", "pt.PortugueseAnalyzer"),
            Map.entry("ro", "ro.RomanianAnalyzer"), Map.entry("ru", "ru.RussianAnalyzer"),
            Map.entry("sr-cyrillic", "sr.SerbianAnalyzer"), Map.entry("sr-latin", "sr.SerbianAnalyzer"),
            Map.entry("es", "es.SpanishAnalyzer"), Map.entry("sv", "sv.SwedishAnalyzer"),
            Map.entry("th", "th.ThaiAnalyzer"), Map.entry("tr", "tr.TurkishAnalyzer"));

    /**
     * A searchable string field as Solr holds it.
     *
     * @param path           the field's path in Azure's words, {@code address/city}
     * @param solrName       the Solr field, {@code address.city}
     * @param multiValued    whether it holds several values: a collection, or a field under a complex collection
     * @param indexAnalyzer  the analyzer for indexing
     * @param searchAnalyzer the analyzer for queries
     * @param synonymMap     the synonym map its queries expand with, or null; Azure allows one
     */
    record TextField(String path, String solrName, boolean multiValued, String indexAnalyzer, String searchAnalyzer,
                     String synonymMap) {
        /**
         * The field type of the field's analysis, shared by the fields with the same: readable, and made unique by
         * a hash of the exact names, as the readable part folds case and punctuation ({@code my-a} and
         * {@code My_A} read the same).
         */
        String typeName() {
            String exact = indexAnalyzer + "\0" + searchAnalyzer + "\0" + (synonymMap == null ? "" : synonymMap);
            return "t_" + typeToken(indexAnalyzer) + "__" + typeToken(searchAnalyzer)
                    + (synonymMap == null ? "" : "__s_" + typeToken(synonymMap))
                    + "_" + SearchAnalysis.hash(exact).substring(0, 8);
        }
    }

    /**
     * What a new collection is given: the Schema API commands, and the files its configset needs (synonyms and word
     * lists), by path.
     */
    record Schema(Map<String, Object> commands, Map<String, String> files) {
    }

    /**
     * A filterable, sortable or facetable field as Solr holds it.
     *
     * @param path       the field's path in Azure's words, {@code rooms/type}
     * @param solrName   the Solr value field, {@code _v_rooms.type}
     * @param type       the EDM type of one value, {@code Edm.String} for a {@code Collection(Edm.String)}
     * @param collection whether the field itself is a collection
     * @param scope      the path of the innermost complex collection the field is under, or {@code ""}
     * @param normalizer what a string value passes through
     */
    record ValueField(String path, String solrName, String type, boolean collection, String scope, boolean filterable,
                      boolean sortable, boolean facetable, UnaryOperator<String> normalizer) {

        /** Whether the Solr field holds several values: a collection, or a field of a complex collection's elements. */
        boolean multiValued() {
            return collection || !scope.isEmpty();
        }

        /** Whether a document has one value of it: neither a collection nor under one. */
        boolean singleValued() {
            return !multiValued();
        }
    }

    /**
     * A complex collection, whose elements are child documents.
     *
     * @param path   its Azure path, {@code rooms} or {@code rooms/beds}
     * @param parent the path of the complex collection it is under, or {@code ""}
     * @param depth  the depth of its elements' documents: 1 for a top-level collection
     */
    record Scope(String path, String parent, int depth) {
    }

    /**
     * A suggester of an index.
     *
     * @param name   its name
     * @param fields its source fields, in the order it names them
     */
    record Suggester(String name, List<TextField> fields) {
    }

    /**
     * A vector field.
     *
     * @param path       the field's path in Azure's words, {@code descriptionVector}
     * @param solrName   the Solr dense vector field, {@code _vec_descriptionVector}
     * @param dimensions how many elements a vector has; for packed bits, how many bits
     * @param element    the EDM type of an element, {@code Edm.Single}
     * @param metric     the similarity metric of its profile's algorithm
     * @param profile    the name of its vector search profile
     * @param indexed    whether Solr holds it: an {@code hnsw} field that is not {@code hamming}; the others are
     *                   compared exactly from the stored vectors
     * @param rescored   whether its profile compresses it and rescores with the original vectors, which
     *                   {@code oversampling} needs
     */
    record VectorField(String path, String solrName, int dimensions, String element, String metric,
                       String profile, boolean indexed, boolean rescored) {

        /** Whether its elements are bytes, as Solr's byte vectors hold them. */
        boolean bytes() {
            return "Edm.SByte".equals(element);
        }
    }

    /** How an index is laid out in Solr: its text, value and vector fields and complex collections. */
    record Layout(List<TextField> textFields, List<ValueField> valueFields, List<Scope> scopes,
                  List<VectorField> vectorFields) {

        Optional<VectorField> vectorField(String path) {
            return vectorFields.stream().filter(field -> field.path().equals(path)).findFirst();
        }

        Optional<ValueField> valueField(String path) {
            return valueFields.stream().filter(field -> field.path().equals(path)).findFirst();
        }

        Optional<Scope> scope(String path) {
            return scopes.stream().filter(scope -> scope.path().equals(path)).findFirst();
        }
    }

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int LAYOUTS_KEPT = 64;
    /** Guarded by itself. In access order, so the least recently used goes first. */
    private static final Map<String, Layout> LAYOUTS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Layout> eldest) {
            return size() > LAYOUTS_KEPT;
        }
    };

    private SearchSolrSchema() {
    }

    /**
     * The layout of an index definition. Every query needs one, and building it builds the fields' normalizers
     * (patterns, mapping tables), so the layouts of the last {@link #LAYOUTS_KEPT} definitions are kept, by their
     * JSON: a definition read from storage is a new object each time, but the same text.
     */
    static Layout layout(Map<String, Object> definition) {
        String key;
        try {
            key = MAPPER.writeValueAsString(definition);
        } catch (JacksonException e) {
            return buildLayout(definition);
        }
        synchronized (LAYOUTS) {
            Layout kept = LAYOUTS.get(key);
            if (kept != null) {
                return kept;
            }
        }
        Layout layout = buildLayout(definition);
        synchronized (LAYOUTS) {
            LAYOUTS.put(key, layout);
        }
        return layout;
    }

    private static Layout buildLayout(Map<String, Object> definition) {
        List<ValueField> values = new ArrayList<>();
        List<Scope> scopes = new ArrayList<>();
        collectValues(fields(definition), "", "", 0, definition, values, scopes);
        List<VectorField> vectors = new ArrayList<>();
        collectVectors(fields(definition), "", definition, vectors);
        return new Layout(textFields(definition), List.copyOf(values), List.copyOf(scopes), List.copyOf(vectors));
    }

    /** The vector fields of {@code fields} and of their complex sub-fields, those under a complex collection aside. */
    private static void collectVectors(List<Map<String, Object>> fields, String prefix, Map<String, Object> definition,
                                       List<VectorField> vectors) {
        for (Map<String, Object> field : fields) {
            String type = String.valueOf(field.get("type"));
            String path = prefix + field.get("name");
            if (COMPLEX.equals(type)) {
                collectVectors(fields(field), path + "/", definition, vectors);
                continue;
            }
            if (!type.startsWith("Collection(") || !(field.get("dimensions") instanceof Number dimensions)
                    || !(field.get("vectorSearchProfile") instanceof String profile)) {
                continue;
            }
            String element = type.substring("Collection(".length(), type.length() - 1);
            Map<String, Object> algorithm = vectorAlgorithm(definition, profile);
            Object parameters = algorithm.get("hnswParameters") instanceof Map<?, ?> hnsw ? hnsw
                    : algorithm.get("exhaustiveKnnParameters");
            String metric = parameters instanceof Map<?, ?> map && map.get("metric") instanceof String named
                    ? named : COSINE;
            vectors.add(new VectorField(path, VECTOR_PREFIX + solrName(path), dimensions.intValue(), element, metric,
                    profile, "hnsw".equals(algorithm.get("kind")) && !HAMMING.equals(metric),
                    rescored(definition, profile)));
        }
    }

    /** The algorithm a vector profile names, or an empty map when the definition has neither. */
    static Map<String, Object> vectorAlgorithm(Map<String, Object> definition, String profile) {
        Map<String, Object> found = vectorSection(definition, "profiles", profile);
        return found.get("algorithm") instanceof String name ? vectorSection(definition, "algorithms", name) : Map.of();
    }

    /**
     * Whether a profile names a compression that rescores with the original vectors: {@code enableRescoring}, or
     * the older {@code rerankWithOriginalVectors}, both on unless turned off.
     */
    private static boolean rescored(Map<String, Object> definition, String profile) {
        if (!(vectorSection(definition, "profiles", profile).get("compression") instanceof String name)) {
            return false;
        }
        Map<String, Object> compression = vectorSection(definition, "compressions", name);
        if (compression.isEmpty() || Boolean.FALSE.equals(compression.get("rerankWithOriginalVectors"))) {
            return false;
        }
        return !(compression.get("rescoringOptions") instanceof Map<?, ?> options)
                || !Boolean.FALSE.equals(options.get("enableRescoring"));
    }

    /** The entry named {@code name} of a list in the {@code vectorSearch} section, or an empty map. */
    static Map<String, Object> vectorSection(Map<String, Object> definition, String list, String name) {
        if (definition.get("vectorSearch") instanceof Map<?, ?> section && section.get(list) instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> map && name.equals(map.get("name"))) {
                    return cast(map);
                }
            }
        }
        return Map.of();
    }

    private static void collectValues(List<Map<String, Object>> fields, String prefix, String scope, int depth,
                                      Map<String, Object> definition, List<ValueField> values, List<Scope> scopes) {
        for (Map<String, Object> field : fields) {
            String type = String.valueOf(field.get("type"));
            String path = prefix + field.get("name");
            if (COMPLEX_COLLECTION.equals(type)) {
                scopes.add(new Scope(path, scope, depth + 1));
                collectValues(fields(field), path + "/", path, depth + 1, definition, values, scopes);
                continue;
            }
            if (COMPLEX.equals(type)) {
                collectValues(fields(field), path + "/", scope, depth, definition, values, scopes);
                continue;
            }
            boolean filterable = Boolean.TRUE.equals(field.get("filterable"));
            boolean sortable = Boolean.TRUE.equals(field.get("sortable"));
            boolean facetable = Boolean.TRUE.equals(field.get("facetable"));
            boolean collection = type.startsWith("Collection(");
            String element = collection ? type.substring("Collection(".length(), type.length() - 1) : type;
            if (!(filterable || sortable || facetable) || solrType(element) == null) {
                continue;
            }
            UnaryOperator<String> normalizer = STRING.equals(element)
                    ? SearchNormalizers.of((String) field.get("normalizer"), definition) : UnaryOperator.identity();
            values.add(new ValueField(path, VALUE_PREFIX + solrName(path), element, collection, scope, filterable,
                    sortable, facetable, normalizer));
        }
    }

    /** The field of an index definition at a path, {@code address/city}, or null when there is none. */
    static Map<String, Object> definitionField(Map<String, Object> definition, String path) {
        List<Map<String, Object>> candidates = fields(definition);
        Map<String, Object> found = null;
        for (String part : path.split("/")) {
            found = candidates.stream().filter(field -> part.equals(field.get("name"))).findFirst().orElse(null);
            if (found == null) {
                return null;
            }
            candidates = fields(found);
        }
        return found;
    }

    /** The Solr type of a value of an EDM type, or null for one Solr does not hold (a vector's elements). */
    static String solrType(String edmType) {
        return switch (edmType) {
            case STRING -> "string";
            case "Edm.Int32" -> "pint";
            case "Edm.Int64" -> "plong";
            case "Edm.Double" -> "pdouble";
            case "Edm.Boolean" -> "boolean";
            case "Edm.DateTimeOffset" -> "pdate";
            case "Edm.GeographyPoint" -> "location";
            default -> null;
        };
    }

    /**
     * The collection of an index: a name Solr accepts and that is the same for the same index in any case, as
     * Azure's index and service names are case-insensitive.
     */
    static String collection(String cloud, String service, String index) {
        String id = String.join("\0", cloud, service, index).toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return "az_" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** The searchable string fields of an index definition, sub-fields of complex fields included. */
    static List<TextField> textFields(Map<String, Object> definition) {
        List<TextField> found = new ArrayList<>();
        collect(fields(definition), "", false, found);
        return found;
    }

    private static void collect(List<Map<String, Object>> fields, String prefix, boolean underCollection,
                                List<TextField> found) {
        for (Map<String, Object> field : fields) {
            String type = String.valueOf(field.get("type"));
            String path = prefix + field.get("name");
            if ("Edm.ComplexType".equals(type) || "Collection(Edm.ComplexType)".equals(type)) {
                collect(fields(field), path + "/", underCollection || type.startsWith("Collection("), found);
                continue;
            }
            boolean text = "Edm.String".equals(type) || "Collection(Edm.String)".equals(type);
            if (!text || !Boolean.TRUE.equals(field.get("searchable"))) {
                continue;
            }
            String analyzer = (String) field.get("analyzer");
            String indexAnalyzer = analyzer != null ? analyzer
                    : field.get("indexAnalyzer") instanceof String name ? name : STANDARD;
            String searchAnalyzer = analyzer != null ? analyzer
                    : field.get("searchAnalyzer") instanceof String name ? name : indexAnalyzer;
            String synonymMap = field.get("synonymMaps") instanceof List<?> maps && !maps.isEmpty()
                    && maps.getFirst() instanceof String map ? map : null;
            found.add(new TextField(path, solrName(path), underCollection || type.startsWith("Collection("),
                    indexAnalyzer, searchAnalyzer, synonymMap));
        }
    }

    /**
     * The suggesters of an index definition, each source field as the text field it is: the definition was checked,
     * so each names searchable string fields.
     */
    static List<Suggester> suggesters(Map<String, Object> definition) {
        if (!(definition.get("suggesters") instanceof List<?> sent)) {
            return List.of();
        }
        List<TextField> text = textFields(definition);
        List<Suggester> suggesters = new ArrayList<>();
        for (Object item : sent) {
            if (!(item instanceof Map<?, ?> suggester) || !(suggester.get("name") instanceof String name)
                    || !(suggester.get("sourceFields") instanceof List<?> paths)) {
                continue;
            }
            List<TextField> fields = new ArrayList<>();
            for (Object path : paths) {
                text.stream().filter(field -> field.path().equals(path)).findFirst()
                        .filter(field -> !fields.contains(field)).ifPresent(fields::add);
            }
            suggesters.add(new Suggester(name, List.copyOf(fields)));
        }
        return List.copyOf(suggesters);
    }

    /** The Solr name of a field path: {@code address/city} is {@code address.city}. */
    static String solrName(String path) {
        return path.replace('/', '.');
    }

    /** The Azure path of a Solr field name. */
    static String azurePath(String solrName) {
        return solrName.replace('.', '/');
    }

    /** The Schema API commands that add an index's field types and fields to its new collection. */
    static Map<String, Object> schema(Map<String, Object> definition) {
        return schema(definition, Map.of()).commands();
    }

    /**
     * The Schema API commands and configset files of an index's new collection.
     *
     * @param synonyms the rules of each synonym map the service has that a field names, by map name; a map the
     *                 service does not have expands nothing
     */
    static Schema schema(Map<String, Object> definition, Map<String, String> synonyms) {
        Layout layout = layout(definition);
        List<TextField> fields = layout.textFields();
        Map<String, Object> similarity = similarity(definition.get("similarity"));
        SearchAnalysis.Files files = new SearchAnalysis.Files();
        Map<String, Map<String, Object>> types = new LinkedHashMap<>();
        List<Map<String, Object>> solrFields = new ArrayList<>();
        for (TextField field : fields) {
            types.computeIfAbsent(field.typeName(),
                    name -> fieldType(name, field, similarity, definition, synonyms, files));
            Map<String, Object> solrField = new LinkedHashMap<>();
            solrField.put("name", field.solrName());
            solrField.put("type", field.typeName());
            solrField.put("indexed", true);
            // Stored for the highlighter, which reads the text it marks up.
            solrField.put("stored", true);
            solrField.put("multiValued", field.multiValued());
            solrFields.add(solrField);
        }
        for (ValueField field : layout.valueFields()) {
            Map<String, Object> solrField = new LinkedHashMap<>();
            solrField.put("name", field.solrName());
            solrField.put("type", solrType(field.type()));
            solrField.put("indexed", true);
            solrField.put("stored", false);
            solrField.put("docValues", true);
            solrField.put("multiValued", field.multiValued());
            solrFields.add(solrField);
        }
        for (VectorField field : layout.vectorFields()) {
            if (!field.indexed()) {
                continue;
            }
            String typeName = vectorTypeName(field);
            types.computeIfAbsent(typeName, name -> vectorType(name, field));
            Map<String, Object> solrField = new LinkedHashMap<>();
            solrField.put("name", field.solrName());
            solrField.put("type", typeName);
            solrField.put("indexed", true);
            solrField.put("stored", false);
            solrFields.add(solrField);
        }
        List<Map<String, Object>> copies = new ArrayList<>();
        List<TextField> sources = new ArrayList<>();
        for (Suggester suggester : suggesters(definition)) {
            suggester.fields().stream().filter(field -> !sources.contains(field)).forEach(sources::add);
        }
        for (TextField source : sources) {
            String suggestType = suggestTypeName(source);
            types.computeIfAbsent(suggestType, name -> suggestType(name, source, similarity, definition, files));
            types.computeIfAbsent(TERMS_TYPE, name -> autocompleteType(name, false));
            types.computeIfAbsent(SHINGLES_TYPE, name -> autocompleteType(name, true));
            // Stored for the highlighter, as the text field is.
            solrFields.add(copyTarget(SUGGEST_PREFIX + source.solrName(), suggestType, true, source.multiValued()));
            // Faceted, so uninvertible: a text field of schema 1.7 is not, and its facets come back empty, unrefused.
            solrFields.add(copyTarget(TERMS_PREFIX + source.solrName(), TERMS_TYPE, false, source.multiValued()));
            solrFields.add(copyTarget(SHINGLES_PREFIX + source.solrName(), SHINGLES_TYPE, false,
                    source.multiValued()));
            Map<String, Object> copy = new LinkedHashMap<>();
            copy.put("source", source.solrName());
            copy.put("dest", List.of(SUGGEST_PREFIX + source.solrName(), TERMS_PREFIX + source.solrName(),
                    SHINGLES_PREFIX + source.solrName()));
            copies.add(copy);
        }
        Map<String, Object> commands = new LinkedHashMap<>();
        if (!types.isEmpty()) {
            commands.put("add-field-type", List.copyOf(types.values()));
        }
        if (!solrFields.isEmpty()) {
            commands.put("add-field", solrFields);
        }
        if (!copies.isEmpty()) {
            commands.put("add-copy-field", copies);
        }
        return new Schema(commands, files.byPath());
    }

    private static Map<String, Object> fieldType(String name, TextField field, Map<String, Object> similarity,
                                                 Map<String, Object> definition, Map<String, String> synonyms,
                                                 SearchAnalysis.Files files) {
        Map<String, Object> type = new LinkedHashMap<>();
        type.put("name", name);
        type.put("class", "solr.TextField");
        type.put("similarity", similarity);
        String rules = field.synonymMap() == null ? null : synonyms.get(field.synonymMap());
        if (rules != null) {
            Optional<SearchAnalysis.Chain> index = SearchAnalysis.chain(field.indexAnalyzer(), definition, files);
            Optional<SearchAnalysis.Chain> query = SearchAnalysis.chain(field.searchAnalyzer(), definition, files);
            if (index.isPresent() && query.isPresent()) {
                // Named by the map (and how its rules are read), so an update of the map rewrites this file in place.
                UnaryOperator<String> charFilters = SearchNormalizers.charFilters(
                        SearchAnalysis.charFilterNames(field.searchAnalyzer(), definition), definition);
                UnaryOperator<String> ruleTerms = query.get().ruleTerms();
                UnaryOperator<String> terms = ruleTerms == UnaryOperator.<String>identity() ? charFilters
                        : term -> ruleTerms.apply(charFilters.apply(term));
                String file = files.addNamed("synonyms", "map\0" + field.synonymMap() + "\0" + field.searchAnalyzer(),
                        SearchSynonymMaps.solrLines(rules, query.get().yieldsToken(), terms));
                type.put("indexAnalyzer", index.get().json(true));
                type.put("queryAnalyzer", query.get().withSynonyms(file).json(false));
                return type;
            }
        }
        Map<String, Object> index = analyzer(field.indexAnalyzer(), definition, files, true);
        Map<String, Object> query = analyzer(field.searchAnalyzer(), definition, files, false);
        if (index.equals(query)) {
            type.put("analyzer", index);
        } else {
            type.put("indexAnalyzer", index);
            type.put("queryAnalyzer", query);
        }
        return type;
    }

    /** The type of a vector field, shared by the vector fields with the same dimensions, elements and similarity. */
    private static String vectorTypeName(VectorField field) {
        return "vec_" + (field.bytes() ? "b" : "f") + field.dimensions() + "_" + lucene(field.metric());
    }

    private static Map<String, Object> vectorType(String name, VectorField field) {
        Map<String, Object> type = new LinkedHashMap<>();
        type.put("name", name);
        type.put("class", "solr.DenseVectorField");
        type.put("vectorDimension", field.dimensions());
        type.put("similarityFunction", lucene(field.metric()));
        type.put("vectorEncoding", field.bytes() ? "BYTE" : "FLOAT32");
        type.put("knnAlgorithm", "hnsw");
        return type;
    }

    /**
     * Lucene's similarity of an Azure metric. A dot product of vectors that are not of unit length is Lucene's
     * maximum inner product, which scores any length.
     */
    static String lucene(String metric) {
        return switch (metric) {
            case EUCLIDEAN -> "euclidean";
            case DOT_PRODUCT -> "maximum_inner_product";
            default -> "cosine";
        };
    }

    /** The type of a source field's n-gram field, shared by the source fields with the same analyzers. */
    private static String suggestTypeName(TextField source) {
        return "sg_" + typeToken(source.indexAnalyzer()) + "__" + typeToken(source.searchAnalyzer()) + "_"
                + SearchAnalysis.hash(source.indexAnalyzer() + "\0" + source.searchAnalyzer()).substring(0, 8);
    }

    /**
     * The n-gram type of a source field: its index analyzer with the start of each term added at its position, so a
     * query term matches the start of a term and a phrase matches consecutive terms; its search analyzer, unchanged,
     * for the query. The starts are cut before the chain's first stemmer, so each start is stemmed as the query term
     * is ({@code runni} finds {@code running}, which stems to {@code run}), and a whole term still meets its stem.
     * The highlighter marks the whole term, as its n-grams carry the term's offsets. A language with no written-out
     * chain reads as the standard analyzer.
     */
    private static Map<String, Object> suggestType(String name, TextField source, Map<String, Object> similarity,
                                                   Map<String, Object> definition, SearchAnalysis.Files files) {
        SearchAnalysis.Chain index = SearchAnalysis.suggestChain(source.indexAnalyzer(), definition, files);
        SearchAnalysis.Chain query = SearchAnalysis.suggestChain(source.searchAnalyzer(), definition, files);
        List<Map<String, Object>> filters = new ArrayList<>(index.filters());
        filters.add(firstStemmer(filters), SearchAnalysis.factory("solr.EdgeNGramFilterFactory", "minGramSize", 1,
                "maxGramSize", MAX_GRAM, "preserveOriginal", true));
        Map<String, Object> type = new LinkedHashMap<>();
        type.put("name", name);
        type.put("class", "solr.TextField");
        type.put("similarity", similarity);
        type.put("indexAnalyzer", new SearchAnalysis.Chain(index.charFilters(), index.tokenizer(), filters).json(true));
        type.put("queryAnalyzer", query.json(false));
        return type;
    }

    /** The position of the first stemming filter of {@code filters}, or their end when none stems. */
    private static int firstStemmer(List<Map<String, Object>> filters) {
        for (int i = 0; i < filters.size(); i++) {
            String type = String.valueOf(filters.get(i).get("class"));
            if (type.contains("Stem") || type.contains("SnowballPorter")) {
                return i;
            }
        }
        return filters.size();
    }

    /** The terms, or the pairs of consecutive terms, of a source field as written, lower-cased. */
    private static Map<String, Object> autocompleteType(String name, boolean shingles) {
        List<Map<String, Object>> filters = new ArrayList<>();
        filters.add(filter("solr.LowerCaseFilterFactory"));
        if (shingles) {
            filters.add(SearchAnalysis.factory("solr.ShingleFilterFactory", "minShingleSize", 2, "maxShingleSize", 2,
                    "outputUnigrams", false));
        }
        Map<String, Object> analyzer = new LinkedHashMap<>();
        analyzer.put("tokenizer", Map.of("class", "solr.StandardTokenizerFactory"));
        analyzer.put("filters", filters);
        Map<String, Object> type = new LinkedHashMap<>();
        type.put("name", name);
        type.put("class", "solr.TextField");
        type.put("analyzer", analyzer);
        return type;
    }

    private static Map<String, Object> copyTarget(String name, String type, boolean stored, boolean multiValued) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("type", type);
        field.put("indexed", true);
        field.put("stored", stored);
        field.put("multiValued", multiValued);
        if (!stored) {
            field.put("uninvertible", true);
        }
        return field;
    }

    /**
     * The Solr analyzer of an analyzer an index names: one the index defines, written out as factories, or a
     * predefined one.
     */
    static Map<String, Object> analyzer(String name, Map<String, Object> definition, SearchAnalysis.Files files,
                                        boolean forIndex) {
        if (SearchAnalysis.component(definition, "analyzers", name).isPresent()) {
            return SearchAnalysis.chain(name, definition, files).orElseThrow().json(forIndex);
        }
        return analyzer(name);
    }

    /** Whether {@code name} is one of Azure's predefined analyzers. */
    static boolean predefinedAnalyzer(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case STANDARD, "standardasciifolding.lucene", "keyword", "simple", "whitespace", "stop", "pattern" -> true;
            default -> lower.endsWith(".lucene") || lower.endsWith(".microsoft");
        };
    }

    /** The Solr analyzer of an Azure analyzer name. */
    static Map<String, Object> analyzer(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "standardasciifolding.lucene" -> chain(Map.of("class", "solr.StandardTokenizerFactory"),
                    filter("solr.LowerCaseFilterFactory"), filter("solr.ASCIIFoldingFilterFactory"));
            case "keyword" -> analyzerClass("core.KeywordAnalyzer");
            case "simple" -> analyzerClass("core.SimpleAnalyzer");
            case "whitespace" -> analyzerClass("core.WhitespaceAnalyzer");
            // Lucene's StopAnalyzer: letters, lowercased, English stopwords removed.
            case "stop" -> chain(Map.of("class", "solr.LetterTokenizerFactory"),
                    filter("solr.LowerCaseFilterFactory"), filter("solr.StopFilterFactory"));
            // Azure's PatternAnalyzer defaults: split on non-word characters, lowercase.
            case "pattern" -> chain(Map.of("class", "solr.PatternTokenizerFactory", "pattern", "\\W+"),
                    filter("solr.LowerCaseFilterFactory"));
            default -> language(lower).map(SearchSolrSchema::analyzerClass)
                    .orElseGet(() -> Map.of("class", STANDARD_CLASS));
        };
    }

    /** The Lucene analyzer of {@code xx.lucene} or {@code xx.microsoft}, when the image has one for the language. */
    private static Optional<String> language(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || !(name.endsWith(".lucene") || name.endsWith(".microsoft"))) {
            return Optional.empty();
        }
        return Optional.ofNullable(LANGUAGES.get(name.substring(0, dot)));
    }

    /** Azure's similarity of the index: BM25 with its {@code k1} and {@code b}, or the classic TF-IDF one. */
    static Map<String, Object> similarity(Object similarity) {
        Map<String, Object> sent = similarity instanceof Map<?, ?> map ? cast(map) : Map.of();
        if (CLASSIC_SIMILARITY.equals(sent.get("@odata.type"))) {
            return Map.of("class", "solr.ClassicSimilarityFactory");
        }
        double k1 = sent.get("k1") instanceof Number number ? number.doubleValue() : DEFAULT_K1;
        double b = sent.get("b") instanceof Number number ? number.doubleValue() : DEFAULT_B;
        Map<String, Object> bm25 = new LinkedHashMap<>();
        bm25.put("class", "solr.BM25SimilarityFactory");
        bm25.put("k1", Double.toString(k1));
        bm25.put("b", Double.toString(b));
        return bm25;
    }

    /**
     * The Solr document of a stored one: its key, the values of its searchable string fields and of its value fields
     * (those under a complex collection gathered from every element), and a child document per element of each
     * complex collection.
     */
    static Map<String, Object> document(Layout layout, String key, Map<String, Object> stored) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put(KEY, key);
        document.put(DEPTH, 0);
        for (TextField field : layout.textFields()) {
            List<Object> values = new ArrayList<>();
            gather(stored, field.path().split("/"), 0, values);
            if (values.isEmpty()) {
                continue;
            }
            document.put(field.solrName(), field.multiValued() ? values : values.getFirst());
        }
        for (ValueField field : layout.valueFields()) {
            putValues(document, field, stored, field.path(), field.multiValued());
        }
        for (VectorField field : layout.vectorFields()) {
            vector(stored, field).filter(vector -> field.indexed()).ifPresent(vector ->
                    document.put(field.solrName(), vector));
        }
        // A document key never starts with '_', and its length makes the rest unambiguous.
        addChildren(document, layout, "", "_" + key.length() + ":" + key, stored);
        return document;
    }

    /**
     * The vector a stored document holds in a vector field: its numbers, as many as the field's dimensions when Solr
     * holds the field. A cosine field leaves out a vector of zeros, which has no direction to compare.
     */
    static Optional<List<Number>> vector(Map<String, Object> stored, VectorField field) {
        Object value = stored;
        for (String segment : field.path().split("/")) {
            value = value instanceof Map<?, ?> map ? map.get(segment) : null;
        }
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return Optional.empty();
        }
        List<Number> numbers = new ArrayList<>();
        boolean zero = true;
        for (Object item : list) {
            if (!(item instanceof Number number)) {
                return Optional.empty();
            }
            numbers.add(number);
            zero &= number.doubleValue() == 0;
        }
        if (field.indexed() && numbers.size() != field.dimensions() || zero && COSINE.equals(field.metric())) {
            return Optional.empty();
        }
        return Optional.of(numbers);
    }

    /**
     * The child documents of the elements of the complex collections directly under {@code scope}. A collection may
     * sit inside plain complex fields of its scope ({@code address/rooms}), so it is found by its path relative to
     * the scope, and its children are labelled by that path, which keeps {@code rooms} and {@code address/rooms}
     * apart.
     */
    private static void addChildren(Map<String, Object> parent, Layout layout, String scope, String parentKey,
                                    Map<String, Object> holder) {
        for (Scope collection : layout.scopes()) {
            if (!collection.parent().equals(scope)) {
                continue;
            }
            String relative = collection.path().substring(scope.isEmpty() ? 0 : scope.length() + 1);
            Object elements = holder;
            for (String segment : relative.split("/")) {
                elements = elements instanceof Map<?, ?> map ? map.get(segment) : null;
            }
            if (!(elements instanceof List<?> list) || list.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> children = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                if (!(list.get(i) instanceof Map<?, ?> element)) {
                    continue;
                }
                Map<String, Object> elementValues = cast(element);
                String childKey = parentKey + "#" + solrName(relative) + "." + i;
                Map<String, Object> child = new LinkedHashMap<>();
                child.put(KEY, childKey);
                child.put(SCOPE, collection.path());
                child.put(DEPTH, collection.depth());
                for (ValueField field : layout.valueFields()) {
                    if (field.scope().equals(collection.path())) {
                        putValues(child, field, elementValues, field.path().substring(collection.path().length() + 1),
                                field.collection());
                    }
                }
                addChildren(child, layout, collection.path(), childKey, elementValues);
                children.add(child);
            }
            if (!children.isEmpty()) {
                parent.put(CHILD_PREFIX + solrName(relative), children);
            }
        }
    }

    private static void putValues(Map<String, Object> document, ValueField field, Map<String, Object> holder,
                                  String relativePath, boolean multiValued) {
        List<Object> raw = new ArrayList<>();
        gather(holder, relativePath.split("/"), 0, raw);
        List<Object> values = new ArrayList<>();
        for (Object value : raw) {
            Object converted = solrValue(field, value);
            if (converted != null) {
                values.add(converted);
            } else if ("NaN".equals(value) && "Edm.Double".equals(field.type())) {
                markNaN(document, field.solrName());
            }
        }
        if (!values.isEmpty()) {
            document.put(field.solrName(), multiValued ? values : values.getFirst());
        }
    }

    /**
     * A stored value as Solr takes it: a string normalized, a point as {@code lat,lon}, the infinities as Java
     * writes them. {@code NaN} is left out, so it equals nothing and is not less or greater than anything, as Azure
     * has it; {@link #NAN} marks that the field holds one.
     */
    static Object solrValue(ValueField field, Object value) {
        return switch (value) {
            case String text when STRING.equals(field.type()) -> field.normalizer().apply(text);
            case String text when "Edm.Double".equals(field.type()) -> switch (text) {
                case "INF" -> "Infinity";
                case "-INF" -> "-Infinity";
                default -> null;
            };
            case Map<?, ?> point when point.get("coordinates") instanceof List<?> coordinates
                    && coordinates.size() == 2 -> coordinates.get(1) + "," + coordinates.get(0);
            default -> value;
        };
    }

    @SuppressWarnings("unchecked")
    private static void markNaN(Map<String, Object> document, String solrName) {
        List<Object> marked = (List<Object>) document.computeIfAbsent(NAN, name -> new ArrayList<>());
        if (!marked.contains(solrName)) {
            marked.add(solrName);
        }
    }

    private static void gather(Object value, String[] path, int depth, List<Object> values) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                gather(item, path, depth, values);
            }
            return;
        }
        if (depth == path.length) {
            if (value != null) {
                values.add(value);
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            gather(map.get(path[depth]), path, depth + 1, values);
        }
    }

    /**
     * The configset every collection starts from: a mutable managed schema holding the key, the fields SolrCloud and
     * child documents need and the types of value fields, no field guessing, and the {@code /select} handler. The types and fields of an index are
     * added with the Schema API.
     */
    static byte[] baseConfigSet() {
        return baseConfigSet(Map.of());
    }

    /**
     * The base configset with more files: the stopword lists and contractions of Solr's {@code _default} configset,
     * by their path in it ({@code lang/stopwords_fr.txt}), which the language chains and stopword filters read.
     */
    static byte[] baseConfigSet(Map<String, String> extra) {
        String solrconfig = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("config")
                .elem("luceneMatchVersion", "10.0")
                .startAttr("schemaFactory", "class", "ManagedIndexSchemaFactory")
                .startAttr("bool", "name", "mutable").raw("true").end("bool")
                .startAttr("str", "name", "managedSchemaResourceName").raw("managed-schema.xml").end("str")
                .end("schemaFactory")
                .startAttr("updateHandler", "class", "solr.DirectUpdateHandler2")
                .selfClose("updateLog")
                .end("updateHandler")
                .selfClose("requestHandler", "name", "/select", "class", "solr.SearchHandler")
                .end("config")
                .build();
        String schema = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .startAttr("schema", "name", "floci-az-search", "version", "1.7")
                .selfClose("fieldType", "name", "string", "class", "solr.StrField")
                .selfClose("fieldType", "name", "plong", "class", "solr.LongPointField")
                .selfClose("fieldType", "name", "pint", "class", "solr.IntPointField")
                .selfClose("fieldType", "name", "pdouble", "class", "solr.DoublePointField")
                .selfClose("fieldType", "name", "pdate", "class", "solr.DatePointField")
                .selfClose("fieldType", "name", "boolean", "class", "solr.BoolField")
                .selfClose("fieldType", "name", "location", "class", "solr.LatLonPointSpatialField")
                .selfClose("fieldType", "name", "_nest_path_", "class", "solr.NestPathField")
                .selfClose("field", "name", KEY, "type", "string", "indexed", "true", "stored", "true",
                        "required", "true")
                .selfClose("field", "name", "_version_", "type", "plong", "indexed", "false", "stored", "false",
                        "docValues", "true")
                .selfClose("field", "name", "_root_", "type", "string", "indexed", "true", "stored", "false")
                .selfClose("field", "name", "_nest_path_", "type", "_nest_path_")
                .selfClose("field", "name", DEPTH, "type", "pint", "indexed", "true", "stored", "false",
                        "docValues", "true")
                .selfClose("field", "name", SCOPE, "type", "string", "indexed", "true", "stored", "false",
                        "docValues", "true")
                .selfClose("field", "name", NAN, "type", "string", "indexed", "true", "stored", "false",
                        "multiValued", "true")
                .elem("uniqueKey", KEY)
                .end("schema")
                .build();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("solrconfig.xml"));
            zip.write(solrconfig.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("managed-schema.xml"));
            zip.write(schema.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (Map.Entry<String, String> file : new TreeMap<>(extra).entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("The Solr configset could not be zipped", e);
        }
        return bytes.toByteArray();
    }

    /**
     * A word list of Solr's {@code _default} configset as one word a line. The Snowball lists hold several words a
     * line and start comments with {@code |}; the others start them with {@code #}.
     */
    static String plainWordList(String content) {
        StringBuilder words = new StringBuilder();
        for (String line : content.split("\r?\n")) {
            String text = line.startsWith("#") ? "" : line;
            int bar = text.indexOf('|');
            if (bar >= 0) {
                text = text.substring(0, bar);
            }
            for (String word : text.trim().split("\\s+")) {
                if (!word.isEmpty()) {
                    words.append(word).append('\n');
                }
            }
        }
        return words.toString();
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    private static Map<String, Object> analyzerClass(String relative) {
        return Map.of("class", LUCENE + relative);
    }

    @SafeVarargs
    private static Map<String, Object> chain(Map<String, Object> tokenizer, Map<String, Object>... filters) {
        Map<String, Object> chain = new LinkedHashMap<>();
        chain.put("tokenizer", tokenizer);
        chain.put("filters", List.of(filters));
        return chain;
    }

    private static Map<String, Object> filter(String factory) {
        return Map.of("class", factory);
    }

    private static String typeToken(String analyzer) {
        return analyzer.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "_");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fields(Map<String, Object> holder) {
        return holder.get("fields") instanceof List<?> fields ? (List<Map<String, Object>>) fields : List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
