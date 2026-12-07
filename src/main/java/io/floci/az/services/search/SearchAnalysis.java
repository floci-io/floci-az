package io.floci.az.services.search;

import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Azure's analysis components as Solr factory chains: the custom analyzers, tokenizers, token filters and char filters
 * of an index, and the predefined ones they name. Pure functions; the word lists a chain needs (stopwords, synonyms,
 * mappings) are collected in a {@link Files}, to be written into the collection's configset.
 *
 * <p>Azure's components are Lucene's, so most map one to one to a Solr factory with the same options. Where the
 * Solr image has nothing to match, a component falls back, and {@code docs/services/search.md} lists each case:
 * <ul>
 *   <li>the {@code microsoft_language_tokenizer} and {@code microsoft_language_stemming_tokenizer} tokenize as the
 *       standard tokenizer;</li>
 *   <li>{@code tokenChars} of the n-gram tokenizers is not applied (Lucene has no such option);</li>
 *   <li>the {@code haasePhonetik} encoder runs as {@code cologne}, and the Snowball {@code kp} and {@code lovins}
 *       stemmers, gone from Lucene 10, run as {@code dutch} and {@code porter};</li>
 *   <li>{@code unique} removes duplicates at the same position only, whatever {@code onlyOnSamePosition} says;</li>
 *   <li>the {@code sorani} stopword list is empty;</li>
 *   <li>a pattern capture filter with several patterns captures with their alternation;</li>
 *   <li>a component an index names but does not define, and is not predefined, is left out.</li>
 * </ul>
 */
final class SearchAnalysis {

    private static final Logger LOG = Logger.getLogger(SearchAnalysis.class);

    private static final String TYPE_PREFIX = "#Microsoft.Azure.Search.";
    private static final String STANDARD = "standard.lucene";
    private static final String STANDARD_TOKENIZER = "solr.StandardTokenizerFactory";
    private static final String PATTERN_TOKENIZER = "solr.PatternTokenizerFactory";
    private static final String LOWER_CASE = "solr.LowerCaseFilterFactory";
    private static final String STOP = "solr.StopFilterFactory";
    private static final String SYNONYM_GRAPH = "solr.SynonymGraphFilterFactory";
    private static final String SNOWBALL = "solr.SnowballPorterFilterFactory";
    private static final String DEFAULT_PATTERN = "\\W+";

    /** Filters that output a token graph; at index time one is followed by {@code FlattenGraphFilter}. */
    private static final Set<String> GRAPH_FILTERS = Set.of("solr.WordDelimiterGraphFilterFactory", SYNONYM_GRAPH);
    /** Filters after which synonyms are matched, so a rule needs no case of its own. */
    private static final Set<String> LOWER_CASE_FILTERS = Set.of(LOWER_CASE, "solr.TurkishLowerCaseFilterFactory",
            "solr.GreekLowerCaseFilterFactory", "solr.IrishLowerCaseFilterFactory");
    /**
     * Tokenizers the synonym filter reads its rules with as the field's text is read. Only tokenizers whose options
     * are all optional: Lucene's synonym filter hands one map of options to each tokenizer it makes, which takes them
     * out, so a tokenizer made again (a reload) gets none. A pattern tokenizer's rules are split in Java instead
     * ({@link Chain#ruleTerms}); the other tokenizers (n-grams, paths) cut a rule into pieces no query term is, so
     * their rules are read with the standard tokenizer.
     */
    private static final Set<String> RULE_TOKENIZERS = Set.of(STANDARD_TOKENIZER, "solr.ClassicTokenizerFactory",
            "solr.WhitespaceTokenizerFactory", "solr.UAX29URLEmailTokenizerFactory", "solr.LetterTokenizerFactory",
            "solr.KeywordTokenizerFactory");
    /** Letters and digits: what a term needs to keep a token through most tokenizers. */
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");
    private static final Pattern LETTER = Pattern.compile("\\p{L}");

    /**
     * The stopword file of each of Azure's stopword lists, copied from Solr's {@code _default} configset into the
     * base configset (see {@link #LANG_FILES}). English is Lucene's default set, so it needs no file.
     */
    private static final Map<String, String> STOPWORD_LISTS = Map.ofEntries(
            Map.entry("arabic", "ar"), Map.entry("armenian", "hy"), Map.entry("basque", "eu"),
            Map.entry("brazilian", "pt"), Map.entry("bulgarian", "bg"), Map.entry("catalan", "ca"),
            Map.entry("czech", "cz"), Map.entry("danish", "da"), Map.entry("dutch", "nl"),
            Map.entry("finnish", "fi"), Map.entry("french", "fr"), Map.entry("galician", "gl"),
            Map.entry("german", "de"), Map.entry("greek", "el"), Map.entry("hindi", "hi"),
            Map.entry("hungarian", "hu"), Map.entry("indonesian", "id"), Map.entry("irish", "ga"),
            Map.entry("italian", "it"), Map.entry("latvian", "lv"), Map.entry("norwegian", "no"),
            Map.entry("persian", "fa"), Map.entry("portuguese", "pt"), Map.entry("romanian", "ro"),
            Map.entry("russian", "ru"), Map.entry("spanish", "es"), Map.entry("swedish", "sv"),
            Map.entry("thai", "th"), Map.entry("turkish", "tr"));

    /** The files of Solr's {@code _default} configset that the base configset copies, under {@code lang/}. */
    static final List<String> LANG_FILES = List.of("stopwords_ar.txt", "stopwords_bg.txt", "stopwords_ca.txt",
            "stopwords_cz.txt", "stopwords_da.txt", "stopwords_de.txt", "stopwords_el.txt", "stopwords_es.txt",
            "stopwords_eu.txt", "stopwords_fa.txt", "stopwords_fi.txt", "stopwords_fr.txt", "stopwords_ga.txt",
            "stopwords_gl.txt", "stopwords_hi.txt", "stopwords_hu.txt", "stopwords_hy.txt", "stopwords_id.txt",
            "stopwords_it.txt", "stopwords_lv.txt", "stopwords_nl.txt", "stopwords_no.txt", "stopwords_pt.txt",
            "stopwords_ro.txt", "stopwords_ru.txt", "stopwords_sv.txt", "stopwords_th.txt", "stopwords_tr.txt",
            "contractions_ca.txt", "contractions_fr.txt", "contractions_ga.txt", "contractions_it.txt");

    /** The Snowball stemmer of each of Azure's Snowball languages, by Lucene 10's names. */
    private static final Map<String, String> SNOWBALL_LANGUAGES = Map.ofEntries(
            Map.entry("armenian", "Armenian"), Map.entry("basque", "Basque"), Map.entry("catalan", "Catalan"),
            Map.entry("danish", "Danish"), Map.entry("dutch", "Dutch"), Map.entry("english", "English"),
            Map.entry("finnish", "Finnish"), Map.entry("french", "French"), Map.entry("german", "German"),
            Map.entry("german2", "German2"), Map.entry("hungarian", "Hungarian"), Map.entry("italian", "Italian"),
            Map.entry("kp", "Dutch"), Map.entry("lovins", "Porter"), Map.entry("norwegian", "Norwegian"),
            Map.entry("porter", "Porter"), Map.entry("portuguese", "Portuguese"), Map.entry("romanian", "Romanian"),
            Map.entry("russian", "Russian"), Map.entry("spanish", "Spanish"), Map.entry("swedish", "Swedish"),
            Map.entry("turkish", "Turkish"));

    private static final Map<String, String> PHONETIC_ENCODERS = Map.ofEntries(
            Map.entry("metaphone", "Metaphone"), Map.entry("doublemetaphone", "DoubleMetaphone"),
            Map.entry("soundex", "Soundex"), Map.entry("refinedsoundex", "RefinedSoundex"),
            Map.entry("caverphone1", "org.apache.commons.codec.language.Caverphone1"),
            Map.entry("caverphone2", "org.apache.commons.codec.language.Caverphone2"),
            Map.entry("cologne", "ColognePhonetic"), Map.entry("koelnerphonetik", "ColognePhonetic"),
            Map.entry("haasephonetik", "ColognePhonetic"), Map.entry("nysiis", "Nysiis"));

    private static final Map<String, String> REGEX_FLAGS = Map.of("CASE_INSENSITIVE", "i", "MULTILINE", "m",
            "DOTALL", "s", "UNICODE_CASE", "u", "COMMENTS", "x", "UNIX_LINES", "d");

    private SearchAnalysis() {
    }

    // ── Chains and files ─────────────────────────────────────────────────────

    /**
     * A Solr analyzer written out as factories.
     *
     * @param charFilters the char filters, in order
     * @param tokenizer   the tokenizer
     * @param filters     the token filters, in order
     */
    record Chain(List<Map<String, Object>> charFilters, Map<String, Object> tokenizer,
                 List<Map<String, Object>> filters) {

        /** The chain as the Schema API takes an analyzer; at index time a token graph is flattened. */
        Map<String, Object> json(boolean forIndex) {
            Map<String, Object> analyzer = new LinkedHashMap<>();
            if (!charFilters.isEmpty()) {
                analyzer.put("charFilters", charFilters);
            }
            analyzer.put("tokenizer", tokenizer);
            List<Map<String, Object>> all = new ArrayList<>(filters);
            if (forIndex && filters.stream().anyMatch(filter -> GRAPH_FILTERS.contains(filter.get("class")))) {
                all.add(factory("solr.FlattenGraphFilterFactory"));
            }
            if (!all.isEmpty()) {
                analyzer.put("filters", all);
            }
            return analyzer;
        }

        /** Whether a letter tokenizer starts the chain, which reads the rules of a synonym filter in it too. */
        /**
         * Whether the tokenizer the rules are read with leaves a token of a rule term, after {@link #ruleTerms}:
         * Solr refuses a whole rules file with a term that analyzes to none. A letter tokenizer needs a letter, a
         * pattern tokenizer's split term a token, the others a letter or a digit.
         */
        Predicate<String> yieldsToken() {
            Object tokenizerClass = tokenizer.get("class");
            if ("solr.LetterTokenizerFactory".equals(tokenizerClass)) {
                return term -> LETTER.matcher(term).find();
            }
            if (PATTERN_TOKENIZER.equals(tokenizerClass)) {
                return term -> !term.isBlank();
            }
            return term -> WORD.matcher(term).find();
        }

        /**
         * A rule term as the synonym filter's tokenizer should read it. With a pattern tokenizer, its tokens joined
         * by spaces, for a whitespace tokenizer to read back (see {@link #RULE_TOKENIZERS}); a token with a space in
         * it is then two. Any other term as it is.
         */
        UnaryOperator<String> ruleTerms() {
            if (!PATTERN_TOKENIZER.equals(tokenizer.get("class"))) {
                return UnaryOperator.identity();
            }
            Pattern pattern = Pattern.compile((String) tokenizer.get("pattern"));
            int group = integer(tokenizer.get("group"), -1);
            return term -> String.join(" ", patternTokens(pattern, group, term));
        }

        /**
         * The chain with a synonym filter reading {@code file}: right after the first lower-casing filter, so the
         * stemmers and folding that follow see the synonyms too, or at the end when there is none.
         */
        Chain withSynonyms(String file) {
            Map<String, Object> synonyms = new LinkedHashMap<>();
            synonyms.put("class", SYNONYM_GRAPH);
            synonyms.put("synonyms", file);
            synonyms.put("format", "solr");
            synonyms.put("ignoreCase", "true");
            synonyms.put("expand", "true");
            Object tokenizerClass = tokenizer.get("class");
            if (RULE_TOKENIZERS.contains(tokenizerClass)) {
                synonyms.put("tokenizerFactory", tokenizerClass);
            } else if (PATTERN_TOKENIZER.equals(tokenizerClass)) {
                // The rule terms come split already (ruleTerms).
                synonyms.put("tokenizerFactory", "solr.WhitespaceTokenizerFactory");
            }
            List<Map<String, Object>> all = new ArrayList<>(filters);
            int at = all.size();
            for (int i = 0; i < all.size(); i++) {
                if (LOWER_CASE_FILTERS.contains(all.get(i).get("class"))) {
                    at = i + 1;
                    break;
                }
            }
            all.add(at, synonyms);
            return new Chain(charFilters, tokenizer, all);
        }
    }

    /**
     * The word lists the chains of one collection need, by their path in its configset. A path is named by its
     * content, so the same list is one file, and the same chain names the same file in every collection.
     */
    static final class Files {
        private final Map<String, String> byPath = new LinkedHashMap<>();

        /** Adds a list of lines under {@code folder} and answers its path. */
        String add(String folder, List<String> lines) {
            String content = String.join("\n", lines) + "\n";
            String path = folder + "/" + hash(content) + ".txt";
            byPath.put(path, content);
            return path;
        }

        /**
         * Adds a list of lines under {@code folder} at a path named by {@code name} rather than the content, so
         * that new content for the same name replaces the file: a synonym map's rules, which an update rewrites in
         * place, with a reload of the collection and no reindexing.
         */
        String addNamed(String folder, String name, List<String> lines) {
            String path = folder + "/" + hash(name) + ".txt";
            byPath.put(path, String.join("\n", lines) + "\n");
            return path;
        }

        Map<String, String> byPath() {
            return Map.copyOf(byPath);
        }
    }

    // ── Analyzers ────────────────────────────────────────────────────────────

    /**
     * The analyzer {@code name} of an index as a chain: a custom analyzer of the index, a predefined one, or a language
     * analyzer whose chain is written out ({@link #languageChain}). Empty for a language analyzer without one, which
     * Solr runs as its Lucene class ({@link SearchSolrSchema#analyzer}).
     */
    static Optional<Chain> chain(String name, Map<String, Object> definition, Files files) {
        Optional<Map<String, Object>> custom = component(definition, "analyzers", name);
        if (custom.isPresent()) {
            return Optional.of(customAnalyzer(custom.get(), definition, files));
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case STANDARD -> Optional.of(chainOf(tokenizer(STANDARD_TOKENIZER), factory(LOWER_CASE)));
            case "standardasciifolding.lucene" -> Optional.of(chainOf(tokenizer(STANDARD_TOKENIZER),
                    factory(LOWER_CASE), factory("solr.ASCIIFoldingFilterFactory")));
            case "keyword" -> Optional.of(chainOf(tokenizer("solr.KeywordTokenizerFactory")));
            case "simple" -> Optional.of(chainOf(tokenizer("solr.LetterTokenizerFactory"), factory(LOWER_CASE)));
            case "whitespace" -> Optional.of(chainOf(tokenizer("solr.WhitespaceTokenizerFactory")));
            case "stop" -> Optional.of(chainOf(tokenizer("solr.LetterTokenizerFactory"), factory(LOWER_CASE),
                    factory(STOP)));
            case "pattern" -> Optional.of(chainOf(patternTokenizer(DEFAULT_PATTERN, null, -1), factory(LOWER_CASE)));
            default -> languageChain(lower);
        };
    }

    /**
     * The chain of a suggester source field's analyzer: the standard one or a language one (a suggester allows no
     * other), or the standard chain for a language with no written-out chain.
     */
    static Chain suggestChain(String name, Map<String, Object> definition, Files files) {
        return chain(name, definition, files).or(() -> chain(STANDARD, definition, files)).orElseThrow();
    }

    /** Whether {@code name} is an analyzer the index defines or a predefined one. */
    static boolean knowsAnalyzer(String name, Map<String, Object> definition) {
        return component(definition, "analyzers", name).isPresent() || SearchSolrSchema.predefinedAnalyzer(name);
    }

    /** A custom analyzer: {@code CustomAnalyzer}, {@code PatternAnalyzer}, {@code StandardAnalyzer} or {@code StopAnalyzer}. */
    private static Chain customAnalyzer(Map<String, Object> analyzer, Map<String, Object> definition, Files files) {
        return switch (kind(analyzer)) {
            case "CustomAnalyzer" -> adHoc(text(analyzer.get("tokenizer"), "standard_v2"),
                    names(analyzer.get("tokenFilters")), names(analyzer.get("charFilters")), definition, files);
            case "PatternAnalyzer" -> {
                List<Map<String, Object>> filters = new ArrayList<>();
                if (!Boolean.FALSE.equals(analyzer.get("lowercase"))) {
                    filters.add(factory(LOWER_CASE));
                }
                stopwords(analyzer.get("stopwords"), files).ifPresent(filters::add);
                yield new Chain(List.of(), patternTokenizer(text(analyzer.get("pattern"), DEFAULT_PATTERN),
                        text(analyzer.get("flags"), null), -1), filters);
            }
            case "StandardAnalyzer" -> {
                List<Map<String, Object>> filters = new ArrayList<>();
                filters.add(factory(LOWER_CASE));
                stopwords(analyzer.get("stopwords"), files).ifPresent(filters::add);
                yield new Chain(List.of(), tokenizer(STANDARD_TOKENIZER, "maxTokenLength",
                        integer(analyzer.get("maxTokenLength"), 255)), filters);
            }
            case "StopAnalyzer" -> chainOf(tokenizer("solr.LetterTokenizerFactory"), factory(LOWER_CASE),
                    stopwords(analyzer.get("stopwords"), files).orElseGet(() -> factory(STOP)));
            default -> chainOf(tokenizer(STANDARD_TOKENIZER), factory(LOWER_CASE));
        };
    }

    /**
     * A chain of a tokenizer, token filters and char filters, each a predefined name or one the index defines: a
     * custom analyzer's parts, or an analyze request's.
     */
    static Chain adHoc(String tokenizerName, List<String> tokenFilterNames, List<String> charFilterNames,
                       Map<String, Object> definition, Files files) {
        List<Map<String, Object>> charFilters = new ArrayList<>();
        for (String name : charFilterNames) {
            charFilter(name, definition, files).ifPresent(charFilters::add);
        }
        List<Map<String, Object>> filters = new ArrayList<>();
        Tokenizer tokenizer = tokenizerOf(tokenizerName, definition);
        filters.addAll(tokenizer.filters());
        for (String name : tokenFilterNames) {
            filters.addAll(tokenFilter(name, definition, files));
        }
        return new Chain(charFilters, tokenizer.factory(), filters);
    }

    /**
     * The Lucene analyzer of a language written out as factories, as Lucene 10 builds it, for a field that needs a
     * synonym filter inside it. The languages without one here keep their Lucene class, and their fields' synonyms are
     * not applied.
     */
    static Optional<Chain> languageChain(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return Optional.empty();
        }
        String code = name.substring(0, dot);
        Map<String, Object> standard = tokenizer(STANDARD_TOKENIZER);
        Map<String, Object> lower = factory(LOWER_CASE);
        return Optional.ofNullable(switch (code) {
            case "en" -> chainOf(standard, factory("solr.EnglishPossessiveFilterFactory"), lower, factory(STOP),
                    factory("solr.PorterStemFilterFactory"));
            case "fr" -> chainOf(standard, elision("lang/contractions_fr.txt"), lower, langStop("fr"),
                    factory("solr.FrenchLightStemFilterFactory"));
            case "de" -> chainOf(standard, lower, langStop("de"), factory("solr.GermanNormalizationFilterFactory"),
                    factory("solr.GermanLightStemFilterFactory"));
            case "es" -> chainOf(standard, lower, langStop("es"), factory("solr.SpanishLightStemFilterFactory"));
            case "it" -> chainOf(standard, elision("lang/contractions_it.txt"), lower, langStop("it"),
                    factory("solr.ItalianLightStemFilterFactory"));
            case "pt-pt" -> chainOf(standard, lower, langStop("pt"), factory("solr.PortugueseLightStemFilterFactory"));
            case "pt-br" -> chainOf(standard, lower, langStop("pt"), factory("solr.BrazilianStemFilterFactory"));
            case "ca" -> chainOf(standard, elision("lang/contractions_ca.txt"), lower, langStop("ca"),
                    snowball("Catalan"));
            case "tr" -> chainOf(standard, factory("solr.ApostropheFilterFactory"),
                    factory("solr.TurkishLowerCaseFilterFactory"), langStop("tr"), snowball("Turkish"));
            case "nl" -> snowballChain("nl", "Dutch");
            case "sv" -> snowballChain("sv", "Swedish");
            case "da" -> snowballChain("da", "Danish");
            case "no", "nb" -> snowballChain("no", "Norwegian");
            case "fi" -> snowballChain("fi", "Finnish");
            case "ru" -> snowballChain("ru", "Russian");
            case "hu" -> snowballChain("hu", "Hungarian");
            case "ro" -> snowballChain("ro", "Romanian");
            case "eu" -> snowballChain("eu", "Basque");
            case "hy" -> snowballChain("hy", "Armenian");
            default -> null;
        });
    }

    private static Chain snowballChain(String code, String language) {
        return chainOf(tokenizer(STANDARD_TOKENIZER), factory(LOWER_CASE), langStop(code), snowball(language));
    }

    // ── Tokenizers ───────────────────────────────────────────────────────────

    /** A tokenizer, and the filters that make it what Azure's is: the {@code lowercase} tokenizer lower-cases. */
    private record Tokenizer(Map<String, Object> factory, List<Map<String, Object>> filters) {
    }

    /** Whether {@code name} is a tokenizer the index defines or a predefined one. */
    static boolean knowsTokenizer(String name, Map<String, Object> definition) {
        return component(definition, "tokenizers", name).isPresent() || predefinedTokenizer(name).isPresent();
    }

    private static Tokenizer tokenizerOf(String name, Map<String, Object> definition) {
        Optional<Map<String, Object>> custom = component(definition, "tokenizers", name);
        if (custom.isPresent()) {
            Map<String, Object> tokenizer = custom.get();
            // Learn: "Paths longer than maxTokenLength are ignored." Lucene's tokenizer has no such option.
            List<Map<String, Object>> after = "PathHierarchyTokenizerV2".equals(kind(tokenizer))
                    ? List.of(factory("solr.LengthFilterFactory", "min", 0,
                            "max", integer(tokenizer.get("maxTokenLength"), MAX_LENGTH)))
                    : List.of();
            return new Tokenizer(customTokenizer(tokenizer), after);
        }
        return predefinedTokenizer(name).orElseGet(() -> new Tokenizer(tokenizer(STANDARD_TOKENIZER), List.of()));
    }

    private static Optional<Tokenizer> predefinedTokenizer(String name) {
        Map<String, Object> factory = switch (name) {
            case "classic" -> tokenizer("solr.ClassicTokenizerFactory");
            case "edgeNGram" -> tokenizer("solr.EdgeNGramTokenizerFactory", "minGramSize", 1, "maxGramSize", 2);
            case "keyword_v2" -> tokenizer("solr.KeywordTokenizerFactory");
            case "letter", "lowercase" -> tokenizer("solr.LetterTokenizerFactory");
            case "microsoft_language_tokenizer", "microsoft_language_stemming_tokenizer", "standard_v2" ->
                    tokenizer(STANDARD_TOKENIZER);
            case "nGram" -> tokenizer("solr.NGramTokenizerFactory", "minGramSize", 1, "maxGramSize", 2);
            case "path_hierarchy_v2" -> tokenizer("solr.PathHierarchyTokenizerFactory");
            case "pattern" -> patternTokenizer(DEFAULT_PATTERN, null, -1);
            case "uax_url_email" -> tokenizer("solr.UAX29URLEmailTokenizerFactory");
            case "whitespace" -> tokenizer("solr.WhitespaceTokenizerFactory");
            default -> null;
        };
        if (factory == null) {
            return Optional.empty();
        }
        return Optional.of(new Tokenizer(factory, "lowercase".equals(name) ? List.of(factory(LOWER_CASE)) : List.of()));
    }

    private static Map<String, Object> customTokenizer(Map<String, Object> tokenizer) {
        int maxTokenLength = integer(tokenizer.get("maxTokenLength"), 255);
        return switch (kind(tokenizer)) {
            case "ClassicTokenizer" -> tokenizer("solr.ClassicTokenizerFactory", "maxTokenLength", maxTokenLength);
            case "EdgeNGramTokenizer" -> tokenizer("solr.EdgeNGramTokenizerFactory",
                    "minGramSize", integer(tokenizer.get("minGram"), 1),
                    "maxGramSize", integer(tokenizer.get("maxGram"), 2));
            case "KeywordTokenizer" -> tokenizer("solr.KeywordTokenizerFactory");
            case "KeywordTokenizerV2" -> tokenizer("solr.KeywordTokenizerFactory", "maxTokenLen",
                    integer(tokenizer.get("maxTokenLength"), 256));
            case "NGramTokenizer" -> tokenizer("solr.NGramTokenizerFactory",
                    "minGramSize", integer(tokenizer.get("minGram"), 1),
                    "maxGramSize", integer(tokenizer.get("maxGram"), 2));
            case "PathHierarchyTokenizerV2" -> tokenizer("solr.PathHierarchyTokenizerFactory",
                    "delimiter", text(tokenizer.get("delimiter"), "/"),
                    "replace", text(tokenizer.get("replacement"), text(tokenizer.get("delimiter"), "/")),
                    "reverse", bool(tokenizer.get("reverse"), false),
                    "skip", integer(tokenizer.get("skip"), 0));
            case "PatternTokenizer" -> patternTokenizer(text(tokenizer.get("pattern"), DEFAULT_PATTERN),
                    text(tokenizer.get("flags"), null), integer(tokenizer.get("group"), -1));
            case "UaxUrlEmailTokenizer" -> tokenizer("solr.UAX29URLEmailTokenizerFactory", "maxTokenLength",
                    maxTokenLength);
            // StandardTokenizer, StandardTokenizerV2 and the Microsoft language tokenizers.
            default -> tokenizer(STANDARD_TOKENIZER, "maxTokenLength", maxTokenLength);
        };
    }

    /**
     * The tokens Lucene's pattern tokenizer makes of {@code term}: with group -1 the non-empty pieces between
     * matches, otherwise the non-empty matches of the group. The index's pattern runs under the index's lock, so it
     * may read at most {@link SearchNormalizers#PATTERN_READS} characters; a term that needs more makes no token,
     * which leaves it out of the rules, the same way every time.
     */
    static List<String> patternTokens(Pattern pattern, int group, String term) {
        try {
            return boundedPatternTokens(pattern, group, term);
        } catch (SearchNormalizers.Bounded.TooCostly e) {
            LOG.warnv("Search: the pattern tokenizer {0} read over {1} characters of a synonym term of {2}; the term"
                    + " is left out of the rules", pattern.pattern(), SearchNormalizers.PATTERN_READS, term.length());
            return List.of();
        }
    }

    private static List<String> boundedPatternTokens(Pattern pattern, int group, String term) {
        List<String> tokens = new ArrayList<>();
        Matcher matcher = pattern.matcher(new SearchNormalizers.Bounded(term, SearchNormalizers.PATTERN_READS));
        int start = 0;
        while (matcher.find()) {
            if (group < 0) {
                if (matcher.start() > start) {
                    tokens.add(term.substring(start, matcher.start()));
                }
                start = matcher.end();
            } else if (matcher.group(group) != null && !matcher.group(group).isEmpty()) {
                tokens.add(matcher.group(group));
            }
        }
        if (group < 0 && start < term.length()) {
            tokens.add(term.substring(start));
        }
        return tokens;
    }

    private static Map<String, Object> patternTokenizer(String pattern, String flags, int group) {
        return tokenizer(PATTERN_TOKENIZER, "pattern", withFlags(pattern, flags), "group", group);
    }

    /**
     * A pattern with Azure's {@code RegexFlags} ({@code CASE_INSENSITIVE|MULTILINE}) written into it, since Solr's
     * pattern factories take no flags: as inline flags, and {@code LITERAL} by quoting. {@code CANON_EQ} has no inline
     * form and is not applied.
     */
    static String withFlags(String pattern, String flags) {
        if (flags == null || flags.isBlank()) {
            return pattern;
        }
        StringBuilder inline = new StringBuilder();
        boolean literal = false;
        for (String flag : flags.split("\\|")) {
            String name = flag.trim().toUpperCase(Locale.ROOT);
            if ("LITERAL".equals(name)) {
                literal = true;
            } else if (REGEX_FLAGS.containsKey(name)) {
                inline.append(REGEX_FLAGS.get(name));
            }
        }
        String body = literal ? Pattern.quote(pattern) : pattern;
        return inline.isEmpty() ? body : "(?" + inline + ")" + body;
    }

    // ── Options Lucene refuses ───────────────────────────────────────────────

    /** The options of a component that hold text, a whole number, or a list of words or rules. */
    private static final Set<String> TEXT_OPTIONS = Set.of("pattern", "flags", "replacement", "delimiter",
            "tokenizer", "language", "encoder", "stopwordsList", "side", "tokenSeparator", "filterToken");
    private static final Set<String> NUMBER_OPTIONS = Set.of("minGram", "maxGram", "maxTokenLength", "skip",
            "group", "minShingleSize", "maxShingleSize", "min", "max", "maxTokenCount", "length", "minWordSize",
            "minSubwordSize", "maxSubwordSize", "bufferSize");
    private static final Set<String> LIST_OPTIONS = Set.of("stopwords", "keepWords", "keywords", "protectedWords",
            "commonWords", "wordList", "articles", "rules", "synonyms", "mappings", "patterns", "tokenFilters",
            "charFilters", "tokenChars", "ignoreScripts");
    /** Azure's limit on a token's length and on the sizes of grams, shingles and words, from the spec. */
    private static final int MAX_LENGTH = 300;

    /**
     * The first option of an index's custom components that Lucene would refuse, in words for the refusal: a value
     * of the wrong type, a pattern or replacement that does not compile, bounds that cannot hold or pass Azure's
     * limit of 300, a word list entry that spans lines, a mapping without a key, a synonym rule Solr cannot parse.
     * Checked when the index is defined, as Azure does, because Solr refusing one would leave the collection unbuilt
     * and the index unsearchable. The words are floci-az's.
     */
    static Optional<String> invalidOption(Map<String, Object> definition) {
        for (String section : List.of("analyzers", "tokenizers", "tokenFilters", "charFilters", "normalizers")) {
            if (!(definition.get(section) instanceof List<?> components)) {
                continue;
            }
            for (Object item : components) {
                if (item instanceof Map<?, ?> raw) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> component = (Map<String, Object>) raw;
                    Optional<String> problem = invalidType(component).or(() -> invalidComponentOption(component));
                    if (problem.isPresent()) {
                        return Optional.of("The " + kind(component) + " '" + component.get("name") + "' is invalid: "
                                + problem.get());
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> invalidType(Map<String, Object> component) {
        for (Map.Entry<String, Object> option : component.entrySet()) {
            String key = option.getKey();
            Object value = option.getValue();
            if (value == null) {
                continue;
            }
            if (TEXT_OPTIONS.contains(key) && !(value instanceof String)) {
                return Optional.of("'" + key + "' must be a string.");
            }
            // Azure's options are Int32; a larger number would wrap into range when converted.
            if (NUMBER_OPTIONS.contains(key) && !(value instanceof Integer
                    || value instanceof Long number && number == number.intValue())) {
                return Optional.of("'" + key + "' must be a whole number from " + Integer.MIN_VALUE + " to "
                        + Integer.MAX_VALUE + ".");
            }
            if (LIST_OPTIONS.contains(key)) {
                if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
                    return Optional.of("'" + key + "' must be a list of strings.");
                }
                if (list.stream().map(String.class::cast).anyMatch(item -> item.indexOf('\n') >= 0
                        || item.indexOf('\r') >= 0)) {
                    return Optional.of("an entry of '" + key + "' cannot span lines.");
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> invalidComponentOption(Map<String, Object> component) {
        return switch (kind(component)) {
            case "PatternAnalyzer" -> invalidPattern(withFlags(text(component.get("pattern"), DEFAULT_PATTERN),
                    text(component.get("flags"), null)));
            case "PatternTokenizer" -> {
                String pattern = withFlags(text(component.get("pattern"), DEFAULT_PATTERN),
                        text(component.get("flags"), null));
                yield invalidPattern(pattern).or(() -> {
                    int group = integer(component.get("group"), -1);
                    int groups = Pattern.compile(pattern).matcher("").groupCount();
                    return group < -1 || group > groups ? Optional.of("'group' must be -1 or a group of the pattern"
                            + " (0 to " + groups + ").") : Optional.empty();
                });
            }
            case "PatternReplaceCharFilter", "PatternReplaceTokenFilter" -> {
                if (!(component.get("pattern") instanceof String pattern) || pattern.isEmpty()) {
                    yield Optional.of("'pattern' is required.");
                }
                yield invalidPattern(pattern).or(() -> invalidReplacement(Pattern.compile(pattern),
                        text(component.get("replacement"), "")));
            }
            case "PatternCaptureTokenFilter" -> names(component.get("patterns")).isEmpty()
                    ? Optional.of("'patterns' needs at least one pattern.")
                    : names(component.get("patterns")).stream().map(SearchAnalysis::invalidPattern)
                            .flatMap(Optional::stream).findFirst();
            case "NGramTokenizer", "EdgeNGramTokenizer", "NGramTokenFilter", "NGramTokenFilterV2",
                 "EdgeNGramTokenFilter", "EdgeNGramTokenFilterV2" -> bounds(integer(component.get("minGram"), 1),
                    integer(component.get("maxGram"), 2), 1, "minGram", "maxGram");
            case "ShingleTokenFilter" -> bounds(integer(component.get("minShingleSize"), 2),
                    integer(component.get("maxShingleSize"), 2), 2, "minShingleSize", "maxShingleSize");
            case "LengthTokenFilter" -> bounds(integer(component.get("min"), 0), integer(component.get("max"), 300),
                    0, "min", "max");
            case "LimitTokenFilter" -> integer(component.get("maxTokenCount"), 1) < 1
                    ? Optional.of("'maxTokenCount' must be at least 1.") : Optional.empty();
            case "TruncateTokenFilter" -> within(integer(component.get("length"), 300), 1, "length");
            case "ClassicTokenizer", "StandardTokenizer", "StandardTokenizerV2", "UaxUrlEmailTokenizer",
                 "KeywordTokenizerV2", "MicrosoftLanguageTokenizer", "MicrosoftLanguageStemmingTokenizer",
                 "StandardAnalyzer" -> within(integer(component.get("maxTokenLength"), 255), 1, "maxTokenLength");
            case "PathHierarchyTokenizerV2" -> {
                for (String key : List.of("delimiter", "replacement")) {
                    if (component.get(key) instanceof String character && character.length() != 1) {
                        yield Optional.of("'" + key + "' must be one character.");
                    }
                }
                yield integer(component.get("skip"), 0) < 0 ? Optional.of("'skip' cannot be negative.")
                        : within(integer(component.get("maxTokenLength"), 300), 1, "maxTokenLength");
            }
            case "DictionaryDecompounderTokenFilter" -> {
                if (names(component.get("wordList")).isEmpty()) {
                    yield Optional.of("'wordList' needs at least one word.");
                }
                yield within(integer(component.get("minWordSize"), 5), 0, "minWordSize")
                        .or(() -> within(integer(component.get("minSubwordSize"), 2), 0, "minSubwordSize"))
                        .or(() -> within(integer(component.get("maxSubwordSize"), 15), 0, "maxSubwordSize"));
            }
            case "MappingCharFilter" -> invalidMappings(names(component.get("mappings")));
            case "SynonymTokenFilter" -> SearchSynonymMaps.syntaxProblem(
                    String.join("\n", names(component.get("synonyms"))))
                    .map(problem -> "rule " + problem.line() + ", '" + problem.rule() + "': " + problem.reason());
            default -> Optional.empty();
        };
    }

    private static Optional<String> invalidPattern(String pattern) {
        try {
            Pattern.compile(pattern);
            return Optional.empty();
        } catch (PatternSyntaxException e) {
            return Optional.of("the pattern '" + pattern + "' is not a valid regular expression ("
                    + e.getDescription() + ").");
        }
    }

    /**
     * A replacement Java's {@code Matcher} would refuse for {@code pattern}, as Lucene's pattern filters use it: a
     * trailing backslash, or a {@code $} that names no group of the pattern.
     */
    static Optional<String> invalidReplacement(Pattern pattern, String replacement) {
        int groups = pattern.matcher("").groupCount();
        for (int i = 0; i < replacement.length(); i++) {
            char c = replacement.charAt(i);
            if (c == '\\') {
                if (++i >= replacement.length()) {
                    return Optional.of("the replacement '" + replacement + "' ends with a backslash.");
                }
            } else if (c == '$') {
                char next = i + 1 < replacement.length() ? replacement.charAt(i + 1) : 0;
                if (next >= '0' && next <= '9') {
                    if (next - '0' > groups) {
                        return Optional.of("the replacement '" + replacement + "' names group " + next
                                + ", and the pattern has " + groups + ".");
                    }
                } else if (next == '{') {
                    int close = replacement.indexOf('}', i + 2);
                    if (close < 0 || !pattern.namedGroups().containsKey(replacement.substring(i + 2, close))) {
                        return Optional.of("the replacement '" + replacement + "' names a group the pattern does"
                                + " not have.");
                    }
                    i = close;
                } else {
                    return Optional.of("the replacement '" + replacement + "' has a '$' that names no group; write"
                            + " '\\$' for a dollar sign.");
                }
            }
        }
        return Optional.empty();
    }

    /** Mappings Lucene's {@code NormalizeCharMap} refuses: without {@code =>}, with an empty key, or a key twice. */
    private static Optional<String> invalidMappings(List<String> rules) {
        Set<String> keys = new HashSet<>();
        for (String rule : rules) {
            int arrow = rule.indexOf("=>");
            if (arrow < 0) {
                return Optional.of("the mapping '" + rule + "' has no '=>'.");
            }
            String key = rule.substring(0, arrow).trim();
            if (key.isEmpty()) {
                return Optional.of("the mapping '" + rule + "' maps nothing: the text before '=>' is empty.");
            }
            if (!keys.add(key)) {
                return Optional.of("'" + key + "' is mapped twice.");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> bounds(int min, int max, int least, String minName, String maxName) {
        if (min < least) {
            return Optional.of("'" + minName + "' must be at least " + least + ".");
        }
        if (min > max) {
            return Optional.of("'" + minName + "' (" + min + ") cannot be greater than '" + maxName + "' (" + max
                    + ").");
        }
        return within(max, least, maxName);
    }

    private static Optional<String> within(int value, int least, String name) {
        return value < least || value > MAX_LENGTH
                ? Optional.of("'" + name + "' must be from " + least + " to " + MAX_LENGTH + ".") : Optional.empty();
    }

    // ── Token filters ────────────────────────────────────────────────────────

    /** The char filters a custom analyzer of the index names, or none for any other analyzer. */
    static List<String> charFilterNames(String analyzer, Map<String, Object> definition) {
        return component(definition, "analyzers", analyzer)
                .filter(custom -> "CustomAnalyzer".equals(kind(custom)))
                .map(custom -> names(custom.get("charFilters")))
                .orElse(List.of());
    }

    /** Whether {@code name} is a token filter the index defines or a predefined one. */
    static boolean knowsTokenFilter(String name, Map<String, Object> definition) {
        return component(definition, "tokenFilters", name).isPresent() || predefinedTokenFilter(name) != null;
    }

    /** The factories of a token filter: one, or none for a name that is neither defined nor predefined. */
    private static List<Map<String, Object>> tokenFilter(String name, Map<String, Object> definition, Files files) {
        Optional<Map<String, Object>> custom = component(definition, "tokenFilters", name);
        if (custom.isPresent()) {
            return customTokenFilter(custom.get(), files);
        }
        Map<String, Object> predefined = predefinedTokenFilter(name);
        return predefined == null ? List.of() : List.of(predefined);
    }

    private static Map<String, Object> predefinedTokenFilter(String name) {
        return switch (name) {
            case "arabic_normalization" -> factory("solr.ArabicNormalizationFilterFactory");
            case "apostrophe" -> factory("solr.ApostropheFilterFactory");
            case "asciifolding" -> factory("solr.ASCIIFoldingFilterFactory");
            case "cjk_bigram" -> factory("solr.CJKBigramFilterFactory");
            case "cjk_width" -> factory("solr.CJKWidthFilterFactory");
            case "classic" -> factory("solr.ClassicFilterFactory");
            case "common_grams" -> factory("solr.CommonGramsFilterFactory");
            case "edgeNGram_v2" -> factory("solr.EdgeNGramFilterFactory", "minGramSize", 1, "maxGramSize", 2);
            case "elision" -> factory("solr.ElisionFilterFactory");
            case "german_normalization" -> factory("solr.GermanNormalizationFilterFactory");
            case "hindi_normalization" -> factory("solr.HindiNormalizationFilterFactory");
            case "indic_normalization" -> factory("solr.IndicNormalizationFilterFactory");
            case "keyword_repeat" -> factory("solr.KeywordRepeatFilterFactory");
            case "kstem" -> factory("solr.KStemFilterFactory");
            case "length" -> factory("solr.LengthFilterFactory", "min", 0, "max", 300);
            case "limit" -> factory("solr.LimitTokenCountFilterFactory", "maxTokenCount", 1);
            case "lowercase" -> factory(LOWER_CASE);
            case "nGram_v2" -> factory("solr.NGramFilterFactory", "minGramSize", 1, "maxGramSize", 2);
            case "persian_normalization" -> factory("solr.PersianNormalizationFilterFactory");
            case "phonetic" -> factory("solr.PhoneticFilterFactory", "encoder", "Metaphone", "inject", false);
            case "porter_stem", "stemmer" -> factory("solr.PorterStemFilterFactory");
            case "reverse" -> factory("solr.ReverseStringFilterFactory");
            case "scandinavian_normalization" -> factory("solr.ScandinavianNormalizationFilterFactory");
            case "scandinavian_folding" -> factory("solr.ScandinavianFoldingFilterFactory");
            case "shingle" -> factory("solr.ShingleFilterFactory");
            case "snowball" -> snowball("English");
            case "sorani_normalization" -> factory("solr.SoraniNormalizationFilterFactory");
            case "stopwords" -> factory(STOP);
            case "trim" -> factory("solr.TrimFilterFactory");
            case "truncate" -> factory("solr.TruncateTokenFilterFactory", "prefixLength", 300);
            case "unique" -> factory("solr.RemoveDuplicatesTokenFilterFactory");
            case "uppercase" -> factory("solr.UpperCaseFilterFactory");
            case "word_delimiter" -> wordDelimiter(Map.of(), null);
            default -> null;
        };
    }

    private static List<Map<String, Object>> customTokenFilter(Map<String, Object> filter, Files files) {
        return switch (kind(filter)) {
            case "AsciiFoldingTokenFilter" -> List.of(factory("solr.ASCIIFoldingFilterFactory", "preserveOriginal",
                    bool(filter.get("preserveOriginal"), false)));
            case "CjkBigramTokenFilter" -> {
                List<String> ignored = names(filter.get("ignoreScripts"));
                yield List.of(factory("solr.CJKBigramFilterFactory",
                        "han", !ignored.contains("han"), "hiragana", !ignored.contains("hiragana"),
                        "katakana", !ignored.contains("katakana"), "hangul", !ignored.contains("hangul"),
                        "outputUnigrams", bool(filter.get("outputUnigrams"), false)));
            }
            case "CommonGramTokenFilter" -> List.of(withWords(factory(bool(filter.get("queryMode"), false)
                            ? "solr.CommonGramsQueryFilterFactory" : "solr.CommonGramsFilterFactory",
                    "ignoreCase", bool(filter.get("ignoreCase"), false)), "words", filter.get("commonWords"), files));
            case "DictionaryDecompounderTokenFilter" -> List.of(withWords(factory(
                    "solr.DictionaryCompoundWordTokenFilterFactory",
                    "minWordSize", integer(filter.get("minWordSize"), 5),
                    "minSubwordSize", integer(filter.get("minSubwordSize"), 2),
                    "maxSubwordSize", integer(filter.get("maxSubwordSize"), 15),
                    "onlyLongestMatch", bool(filter.get("onlyLongestMatch"), false)),
                    "dictionary", filter.get("wordList"), files));
            case "EdgeNGramTokenFilter", "EdgeNGramTokenFilterV2" -> {
                Map<String, Object> grams = factory("solr.EdgeNGramFilterFactory",
                        "minGramSize", integer(filter.get("minGram"), 1),
                        "maxGramSize", integer(filter.get("maxGram"), 2));
                // Lucene dropped the back side; n-grams of the reversed token, reversed, are the same.
                yield "back".equals(filter.get("side"))
                        ? List.of(factory("solr.ReverseStringFilterFactory"), grams,
                        factory("solr.ReverseStringFilterFactory"))
                        : List.of(grams);
            }
            case "ElisionTokenFilter" -> List.of(withWords(factory("solr.ElisionFilterFactory", "ignoreCase", true),
                    "articles", filter.get("articles"), files));
            case "KeepTokenFilter" -> List.of(withWords(factory("solr.KeepWordFilterFactory",
                    "ignoreCase", bool(filter.get("keepWordsCase"), false)), "words", filter.get("keepWords"), files));
            case "KeywordMarkerTokenFilter" -> List.of(withWords(factory("solr.KeywordMarkerFilterFactory",
                    "ignoreCase", bool(filter.get("ignoreCase"), false)), "protected", filter.get("keywords"), files));
            case "LengthTokenFilter" -> List.of(factory("solr.LengthFilterFactory",
                    "min", integer(filter.get("min"), 0), "max", integer(filter.get("max"), 300)));
            case "LimitTokenFilter" -> List.of(factory("solr.LimitTokenCountFilterFactory",
                    "maxTokenCount", integer(filter.get("maxTokenCount"), 1),
                    "consumeAllTokens", bool(filter.get("consumeAllTokens"), false)));
            case "NGramTokenFilter", "NGramTokenFilterV2" -> List.of(factory("solr.NGramFilterFactory",
                    "minGramSize", integer(filter.get("minGram"), 1),
                    "maxGramSize", integer(filter.get("maxGram"), 2)));
            case "PatternCaptureTokenFilter" -> {
                List<String> patterns = names(filter.get("patterns"));
                String pattern = patterns.size() == 1 ? patterns.getFirst()
                        : String.join("|", patterns.stream().map(p -> "(?:" + p + ")").toList());
                yield List.of(factory("solr.PatternCaptureGroupFilterFactory", "pattern", pattern,
                        "preserve_original", bool(filter.get("preserveOriginal"), true)));
            }
            case "PatternReplaceTokenFilter" -> List.of(factory("solr.PatternReplaceFilterFactory",
                    "pattern", text(filter.get("pattern"), ""), "replacement", text(filter.get("replacement"), ""),
                    "replace", "all"));
            case "PhoneticTokenFilter" -> {
                String encoder = text(filter.get("encoder"), "metaphone").toLowerCase(Locale.ROOT);
                yield "beidermorse".equals(encoder) ? List.of(factory("solr.BeiderMorseFilterFactory"))
                        : List.of(factory("solr.PhoneticFilterFactory",
                        "encoder", PHONETIC_ENCODERS.getOrDefault(encoder, "Metaphone"),
                        "inject", !bool(filter.get("replace"), true)));
            }
            case "ShingleTokenFilter" -> List.of(factory("solr.ShingleFilterFactory",
                    "maxShingleSize", integer(filter.get("maxShingleSize"), 2),
                    "minShingleSize", integer(filter.get("minShingleSize"), 2),
                    "outputUnigrams", bool(filter.get("outputUnigrams"), true),
                    "outputUnigramsIfNoShingles", bool(filter.get("outputUnigramsIfNoShingles"), false),
                    "tokenSeparator", text(filter.get("tokenSeparator"), " "),
                    "fillerToken", text(filter.get("filterToken"), "_")));
            case "SnowballTokenFilter" -> List.of(snowball(SNOWBALL_LANGUAGES.getOrDefault(
                    text(filter.get("language"), "english").toLowerCase(Locale.ROOT), "English")));
            case "StemmerTokenFilter" -> List.of(stemmer(text(filter.get("language"), "english")));
            case "StemmerOverrideTokenFilter" -> List.of(factory("solr.StemmerOverrideFilterFactory",
                    "dictionary", files.add("words", overrides(names(filter.get("rules"))))));
            case "StopwordsTokenFilter" -> {
                Map<String, Object> stop = factory(bool(filter.get("removeTrailing"), true) ? STOP
                        : "solr.SuggestStopFilterFactory", "ignoreCase", bool(filter.get("ignoreCase"), false));
                List<String> words = names(filter.get("stopwords"));
                if (!words.isEmpty()) {
                    stop.put("words", files.add("words", words));
                } else {
                    String list = text(filter.get("stopwordsList"), "english").toLowerCase(Locale.ROOT);
                    if ("sorani".equals(list)) {
                        // Solr has no Sorani list.
                        yield List.of();
                    }
                    if (STOPWORD_LISTS.containsKey(list)) {
                        stop.put("words", "lang/stopwords_" + STOPWORD_LISTS.get(list) + ".txt");
                    }
                }
                yield List.of(stop);
            }
            case "SynonymTokenFilter" -> List.of(factory(SYNONYM_GRAPH,
                    "synonyms", files.add("synonyms", SearchSynonymMaps.solrLines(
                            String.join("\n", names(filter.get("synonyms"))))),
                    "format", "solr", "ignoreCase", bool(filter.get("ignoreCase"), false),
                    "expand", bool(filter.get("expand"), true)));
            case "TruncateTokenFilter" -> List.of(factory("solr.TruncateTokenFilterFactory", "prefixLength",
                    integer(filter.get("length"), 300)));
            case "UniqueTokenFilter" -> List.of(factory("solr.RemoveDuplicatesTokenFilterFactory"));
            case "WordDelimiterTokenFilter" -> List.of(wordDelimiter(filter, files));
            default -> List.of();
        };
    }

    private static Map<String, Object> wordDelimiter(Map<String, Object> filter, Files files) {
        Map<String, Object> factory = factory("solr.WordDelimiterGraphFilterFactory",
                "generateWordParts", flag(filter.get("generateWordParts"), true),
                "generateNumberParts", flag(filter.get("generateNumberParts"), true),
                "catenateWords", flag(filter.get("catenateWords"), false),
                "catenateNumbers", flag(filter.get("catenateNumbers"), false),
                "catenateAll", flag(filter.get("catenateAll"), false),
                "splitOnCaseChange", flag(filter.get("splitOnCaseChange"), true),
                "preserveOriginal", flag(filter.get("preserveOriginal"), false),
                "splitOnNumerics", flag(filter.get("splitOnNumerics"), true),
                "stemEnglishPossessive", flag(filter.get("stemEnglishPossessive"), true));
        List<String> protectedWords = names(filter.get("protectedWords"));
        if (files != null && !protectedWords.isEmpty()) {
            factory.put("protected", files.add("words", protectedWords));
        }
        return factory;
    }

    /** The stemmer of a language, by the names of Azure's {@code StemmerTokenFilterLanguage}. */
    private static Map<String, Object> stemmer(String language) {
        return switch (language) {
            case "arabic" -> factory("solr.ArabicStemFilterFactory");
            case "brazilian" -> factory("solr.BrazilianStemFilterFactory");
            case "bulgarian" -> factory("solr.BulgarianStemFilterFactory");
            case "czech" -> factory("solr.CzechStemFilterFactory");
            case "lightEnglish" -> factory("solr.KStemFilterFactory");
            case "minimalEnglish" -> factory("solr.EnglishMinimalStemFilterFactory");
            case "possessiveEnglish" -> factory("solr.EnglishPossessiveFilterFactory");
            case "porter2" -> snowball("English");
            case "lightFinnish" -> factory("solr.FinnishLightStemFilterFactory");
            case "lightFrench" -> factory("solr.FrenchLightStemFilterFactory");
            case "minimalFrench" -> factory("solr.FrenchMinimalStemFilterFactory");
            case "galician" -> factory("solr.GalicianStemFilterFactory");
            case "minimalGalician" -> factory("solr.GalicianMinimalStemFilterFactory");
            case "lightGerman" -> factory("solr.GermanLightStemFilterFactory");
            case "minimalGerman" -> factory("solr.GermanMinimalStemFilterFactory");
            case "greek" -> factory("solr.GreekStemFilterFactory");
            case "hindi" -> factory("solr.HindiStemFilterFactory");
            case "lightHungarian" -> factory("solr.HungarianLightStemFilterFactory");
            case "indonesian" -> factory("solr.IndonesianStemFilterFactory");
            case "irish" -> snowball("Irish");
            case "lightItalian" -> factory("solr.ItalianLightStemFilterFactory");
            case "sorani" -> factory("solr.SoraniStemFilterFactory");
            case "latvian" -> factory("solr.LatvianStemFilterFactory");
            case "lightNorwegian" -> factory("solr.NorwegianLightStemFilterFactory");
            case "minimalNorwegian" -> factory("solr.NorwegianMinimalStemFilterFactory");
            case "lightNynorsk" -> factory("solr.NorwegianLightStemFilterFactory", "variant", "nn");
            case "minimalNynorsk" -> factory("solr.NorwegianMinimalStemFilterFactory", "variant", "nn");
            case "lightPortuguese" -> factory("solr.PortugueseLightStemFilterFactory");
            case "minimalPortuguese" -> factory("solr.PortugueseMinimalStemFilterFactory");
            case "portugueseRslp" -> factory("solr.PortugueseStemFilterFactory");
            case "lightRussian" -> factory("solr.RussianLightStemFilterFactory");
            case "lightSpanish" -> factory("solr.SpanishLightStemFilterFactory");
            case "lightSwedish" -> factory("solr.SwedishLightStemFilterFactory");
            case "dutchKp" -> snowball("Dutch");
            case "english", "lovins" -> factory("solr.PorterStemFilterFactory");
            // armenian, basque, catalan, danish, dutch, finnish, french, german, german2, hungarian, italian,
            // norwegian, portuguese, romanian, russian, spanish, swedish, turkish: their Snowball stemmers.
            default -> snowball(SNOWBALL_LANGUAGES.getOrDefault(language.toLowerCase(Locale.ROOT), "English"));
        };
    }

    // ── Char filters ─────────────────────────────────────────────────────────

    /** Whether {@code name} is a char filter the index defines or the predefined {@code html_strip}. */
    static boolean knowsCharFilter(String name, Map<String, Object> definition) {
        return component(definition, "charFilters", name).isPresent() || "html_strip".equals(name);
    }

    private static Optional<Map<String, Object>> charFilter(String name, Map<String, Object> definition,
                                                            Files files) {
        Optional<Map<String, Object>> custom = component(definition, "charFilters", name);
        if (custom.isEmpty()) {
            return "html_strip".equals(name) ? Optional.of(factory("solr.HTMLStripCharFilterFactory"))
                    : Optional.empty();
        }
        Map<String, Object> filter = custom.get();
        return switch (kind(filter)) {
            case "MappingCharFilter" -> Optional.of(factory("solr.MappingCharFilterFactory", "mapping",
                    files.add("mappings", mappings(names(filter.get("mappings"))))));
            case "PatternReplaceCharFilter" -> Optional.of(factory("solr.PatternReplaceCharFilterFactory",
                    "pattern", text(filter.get("pattern"), ""), "replacement", text(filter.get("replacement"), "")));
            default -> Optional.empty();
        };
    }

    /** Azure's {@code a=>b} mappings in the format of Solr's mapping file: {@code "a" => "b"}. */
    static List<String> mappings(List<String> rules) {
        List<String> lines = new ArrayList<>();
        for (String rule : rules) {
            int arrow = rule.indexOf("=>");
            if (arrow < 0) {
                continue;
            }
            lines.add(quote(rule.substring(0, arrow).trim()) + " => " + quote(rule.substring(arrow + 2).trim()));
        }
        return lines;
    }

    /** Azure's stemmer overrides, {@code running, runs => run}, as Solr's dictionary: a word and its stem a line. */
    static List<String> overrides(List<String> rules) {
        List<String> lines = new ArrayList<>();
        for (String rule : rules) {
            int arrow = rule.indexOf("=>");
            if (arrow < 0) {
                continue;
            }
            String stem = rule.substring(arrow + 2).trim();
            for (String word : rule.substring(0, arrow).split(",")) {
                if (!word.isBlank()) {
                    lines.add(word.trim() + "\t" + stem);
                }
            }
        }
        return lines;
    }

    private static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    /** A component the index defines in {@code section}, by name. */
    static Optional<Map<String, Object>> component(Map<String, Object> definition, String section, String name) {
        if (name == null || !(definition.get(section) instanceof List<?> components)) {
            return Optional.empty();
        }
        for (Object candidate : components) {
            if (candidate instanceof Map<?, ?> component && name.equals(component.get("name"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) component;
                return Optional.of(typed);
            }
        }
        return Optional.empty();
    }

    /** The kind of a component, its {@code @odata.type} without the namespace: {@code CustomAnalyzer}. */
    private static String kind(Map<String, Object> component) {
        String type = String.valueOf(component.get("@odata.type"));
        return type.startsWith(TYPE_PREFIX) ? type.substring(TYPE_PREFIX.length()) : type;
    }

    private static Optional<Map<String, Object>> stopwords(Object words, Files files) {
        List<String> list = names(words);
        return list.isEmpty() ? Optional.empty()
                : Optional.of(factory(STOP, "words", files.add("words", list)));
    }

    private static Map<String, Object> withWords(Map<String, Object> factory, String parameter, Object words,
                                                 Files files) {
        List<String> list = names(words);
        if (!list.isEmpty()) {
            factory.put(parameter, files.add("words", list));
        }
        return factory;
    }

    private static Map<String, Object> langStop(String code) {
        return factory(STOP, "words", "lang/stopwords_" + code + ".txt", "ignoreCase", true);
    }

    private static Map<String, Object> elision(String articles) {
        return factory("solr.ElisionFilterFactory", "articles", articles, "ignoreCase", true);
    }

    private static Map<String, Object> snowball(String language) {
        return factory(SNOWBALL, "language", language);
    }

    @SafeVarargs
    private static Chain chainOf(Map<String, Object> tokenizer, Map<String, Object>... filters) {
        return new Chain(List.of(), tokenizer, List.of(filters));
    }

    private static Map<String, Object> tokenizer(String factoryClass, Object... options) {
        return factory(factoryClass, options);
    }

    /** A factory with its options, every value as the string Solr reads it from. */
    static Map<String, Object> factory(String factoryClass, Object... options) {
        Map<String, Object> factory = new LinkedHashMap<>();
        factory.put("class", factoryClass);
        for (int i = 0; i < options.length; i += 2) {
            factory.put((String) options[i], String.valueOf(options[i + 1]));
        }
        return factory;
    }

    private static List<String> names(Object list) {
        if (!(list instanceof List<?> items)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object item : items) {
            if (item != null) {
                names.add(String.valueOf(item));
            }
        }
        return names;
    }

    private static String text(Object value, String fallback) {
        return value instanceof String text && !text.isEmpty() ? text : fallback;
    }

    private static int integer(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static boolean bool(Object value, boolean fallback) {
        return value instanceof Boolean flag ? flag : fallback;
    }

    /** A boolean option as the word delimiter takes it: {@code 1} or {@code 0}. */
    private static int flag(Object value, boolean fallback) {
        return bool(value, fallback) ? 1 : 0;
    }

    /** The first 16 hex digits of the SHA-256 of {@code content}. */
    static String hash(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
