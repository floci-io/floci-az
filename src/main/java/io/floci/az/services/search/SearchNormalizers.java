package io.floci.az.services.search;

import org.jboss.logging.Logger;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Azure's normalizers, which make filters, sorting and facets on a string field ignore case or accents: the value
 * Solr holds for a filterable, sortable or facetable string and the string literals compared with it both pass
 * through the field's normalizer. They run here, in Java, so that Solr's docValues hold the normalized value; and
 * {@code search.analyze} with a {@code normalizer} answers from here too.
 *
 * <p>The predefined ones are Lucene's filters over the whole value, as Azure's are: {@code lowercase},
 * {@code uppercase}, {@code asciifolding}, {@code elision} and {@code standard} (lowercase, then asciifolding). A
 * custom normalizer of the index applies its char filters (the index's {@code mapping} and {@code pattern_replace}
 * ones), then its token filters, in order. The token filters a normalizer may name are those, and
 * {@code arabic_normalization}, {@code cjk_width}, {@code german_normalization}, {@code persian_normalization},
 * {@code scandinavian_normalization} and {@code scandinavian_folding}, written after Lucene's; the index's own
 * {@code asciifolding} and {@code elision} filters apply with their options. {@code hindi_normalization},
 * {@code indic_normalization} and {@code sorani_normalization} are not applied.
 *
 * <p>ASCII folding covers the Latin letters with diacritics, the common ligatures, and the characters whose
 * compatibility form is ASCII ({@code ①} is {@code 1}, {@code ⑽} is {@code (10)}), as Lucene's
 * {@code ASCIIFoldingFilter} does for them.
 */
final class SearchNormalizers {

    private static final Logger LOG = Logger.getLogger(SearchNormalizers.class);
    private static final String TYPE_PREFIX = "#Microsoft.Azure.Search.";
    /**
     * How many characters an index's own pattern may read of one value: a {@code pattern_replace} char filter's,
     * and a pattern tokenizer's splitting a synonym rule term.
     */
    static final long PATTERN_READS = 10_000_000L;
    /** Lucene's {@code ElisionFilter} articles for French, its default. */
    private static final List<String> ARTICLES = List.of("l", "m", "t", "qu", "n", "s", "j", "d", "c", "jusqu",
            "quoiqu", "lorsqu", "puisqu");
    private static final Set<String> PREDEFINED = Set.of("asciifolding", "elision", "lowercase", "standard",
            "uppercase");
    private static final Map<Character, String> FOLDED = Map.ofEntries(
            Map.entry('ß', "ss"), Map.entry('Æ', "AE"), Map.entry('æ', "ae"), Map.entry('Ø', "O"),
            Map.entry('ø', "o"), Map.entry('Œ', "OE"), Map.entry('œ', "oe"), Map.entry('Ł', "L"),
            Map.entry('ł', "l"), Map.entry('Đ', "D"), Map.entry('đ', "d"), Map.entry('Þ', "TH"),
            Map.entry('þ', "th"), Map.entry('ı', "i"), Map.entry('Ħ', "H"), Map.entry('ħ', "h"), Map.entry('℉', "F"), Map.entry('℃', "C"));
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    /** Lucene's {@code CJKWidthFilter}: the full-width katakana of each half-width one from U+FF65 to U+FF9F. */
    private static final char[] KANA = {
        '・', 'ヲ', 'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ャ', 'ュ', 'ョ',
        'ッ', 'ー', 'ア', 'イ', 'ウ', 'エ', 'オ', 'カ', 'キ', 'ク',
        'ケ', 'コ', 'サ', 'シ', 'ス', 'セ', 'ソ', 'タ', 'チ', 'ツ',
        'テ', 'ト', 'ナ', 'ニ', 'ヌ', 'ネ', 'ノ', 'ハ', 'ヒ', 'フ',
        'ヘ', 'ホ', 'マ', 'ミ', 'ム', 'メ', 'モ', 'ヤ', 'ユ', 'ヨ',
        'ラ', 'リ', 'ル', 'レ', 'ロ', 'ワ', 'ン', '゙', '゚'};

    private SearchNormalizers() {
    }

    /** The normalizer an index's field names, or none: {@code null} or a name the index does not define. */
    static UnaryOperator<String> of(String name, Map<String, Object> definition) {
        if (name == null || name.isBlank()) {
            return UnaryOperator.identity();
        }
        if (PREDEFINED.contains(name.toLowerCase(Locale.ROOT))) {
            return "standard".equalsIgnoreCase(name) ? value -> fold(value.toLowerCase(Locale.ROOT))
                    : predefinedFilter(name.toLowerCase(Locale.ROOT));
        }
        return SearchAnalysis.component(definition, "normalizers", name)
                .map(custom -> custom(custom, definition))
                .orElse(UnaryOperator.identity());
    }

    /** Whether {@code name} is a predefined normalizer or one the index defines. */
    static boolean exists(String name, Map<String, Object> definition) {
        return name != null && (PREDEFINED.contains(name.toLowerCase(Locale.ROOT))
                || SearchAnalysis.component(definition, "normalizers", name).isPresent());
    }

    /**
     * The index's {@code mapping} and {@code pattern_replace} char filters among {@code names}, in order, as one
     * function; the others are left out. A field's synonym rules pass through its analyzer's, so that they match the
     * text the field's tokenizer sees.
     */
    static UnaryOperator<String> charFilters(List<String> names, Map<String, Object> definition) {
        List<UnaryOperator<String>> chain = new ArrayList<>();
        for (String name : names) {
            charFilter(name, definition).ifPresent(chain::add);
        }
        if (chain.isEmpty()) {
            return UnaryOperator.identity();
        }
        return value -> {
            String result = value;
            for (UnaryOperator<String> step : chain) {
                result = step.apply(result);
            }
            return result;
        };
    }

    private static UnaryOperator<String> custom(Map<String, Object> normalizer, Map<String, Object> definition) {
        List<UnaryOperator<String>> chain = new ArrayList<>();
        for (String name : names(normalizer.get("charFilters"))) {
            charFilter(name, definition).ifPresent(chain::add);
        }
        for (String name : names(normalizer.get("tokenFilters"))) {
            tokenFilter(name, definition).ifPresent(chain::add);
        }
        return value -> {
            String result = value;
            for (UnaryOperator<String> step : chain) {
                result = step.apply(result);
            }
            return result;
        };
    }

    private static Optional<UnaryOperator<String>> tokenFilter(String name, Map<String, Object> definition) {
        Optional<Map<String, Object>> custom = SearchAnalysis.component(definition, "tokenFilters", name);
        if (custom.isPresent()) {
            Map<String, Object> filter = custom.get();
            return switch (kind(filter)) {
                case "AsciiFoldingTokenFilter" -> Optional.of(SearchNormalizers::fold);
                case "ElisionTokenFilter" -> {
                    List<String> articles = names(filter.get("articles")).stream()
                            .map(article -> article.toLowerCase(Locale.ROOT)).toList();
                    yield Optional.of(value -> elide(value, articles.isEmpty() ? ARTICLES : articles));
                }
                default -> Optional.empty();
            };
        }
        return Optional.ofNullable(switch (name) {
            case "lowercase", "uppercase", "asciifolding", "elision" -> predefinedFilter(name);
            case "arabic_normalization" -> SearchNormalizers::arabic;
            case "cjk_width" -> SearchNormalizers::cjkWidth;
            case "german_normalization" -> SearchNormalizers::german;
            case "persian_normalization" -> SearchNormalizers::persian;
            case "scandinavian_normalization" -> value -> scandinavian(value, false);
            case "scandinavian_folding" -> value -> scandinavian(value, true);
            default -> null;
        });
    }

    private static UnaryOperator<String> predefinedFilter(String name) {
        return switch (name) {
            case "uppercase" -> value -> value.toUpperCase(Locale.ROOT);
            case "asciifolding" -> SearchNormalizers::fold;
            case "elision" -> value -> elide(value, ARTICLES);
            default -> value -> value.toLowerCase(Locale.ROOT);
        };
    }

    /** The index's {@code mapping} or {@code pattern_replace} char filter; any other is not applied. */
    private static Optional<UnaryOperator<String>> charFilter(String name, Map<String, Object> definition) {
        Optional<Map<String, Object>> custom = SearchAnalysis.component(definition, "charFilters", name);
        if (custom.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> filter = custom.get();
        return switch (kind(filter)) {
            case "MappingCharFilter" -> Optional.of(mapping(names(filter.get("mappings"))));
            case "PatternReplaceCharFilter" -> {
                try {
                    Pattern pattern = Pattern.compile(filter.get("pattern") instanceof String text ? text : "");
                    String replacement = filter.get("replacement") instanceof String text ? text : "";
                    yield Optional.of(patternReplace(name, pattern, replacement));
                } catch (PatternSyntaxException e) {
                    // Not reached for an index defined now: SearchIndexes refuses the pattern
                    // (SearchAnalysis.invalidOption), as it would leave the collection unbuilt.
                    yield Optional.empty();
                }
            }
            default -> Optional.empty();
        };
    }

    /**
     * A {@code pattern_replace} char filter with a bounded cost: the index's own pattern runs on every value of a
     * normalized field and every literal compared with one, under the index's lock, so a pattern that backtracks
     * without end would hold up every request to the index. A value the pattern reads more than
     * {@link #PATTERN_READS} characters of (a few tens of milliseconds) is left as it was. The bound is a count, not a
     * time, so the same value always comes out the same, whether it is a document's or a filter's literal.
     */
    private static UnaryOperator<String> patternReplace(String name, Pattern pattern, String replacement) {
        AtomicBoolean warned = new AtomicBoolean();
        return value -> {
            try {
                return pattern.matcher(new Bounded(value, PATTERN_READS)).replaceAll(replacement);
            } catch (Bounded.TooCostly e) {
                if (warned.compareAndSet(false, true)) {
                    LOG.warnv("Search: the char filter {0} read over {1} characters of a value of {2}; such values"
                            + " are left as they are", name, PATTERN_READS, value.length());
                }
                return value;
            }
        };
    }

    /** Text that stops a regular expression reading it past a number of characters, its subsequences included. */
    static final class Bounded implements CharSequence {

        /** Thrown to the matcher's caller when the reads run out. */
        static final class TooCostly extends RuntimeException {
            TooCostly() {
                super(null, null, false, false);
            }
        }

        private final CharSequence text;
        /** The reads left; shared with the subsequences. */
        private final long[] left;

        Bounded(CharSequence text, long reads) {
            this(text, new long[] {reads});
        }

        private Bounded(CharSequence text, long[] left) {
            this.text = text;
            this.left = left;
        }

        @Override
        public char charAt(int index) {
            if (--left[0] < 0) {
                throw new TooCostly();
            }
            return text.charAt(index);
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Bounded(text.subSequence(start, end), left);
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    /**
     * Lucene's {@code MappingCharFilter} over Azure's {@code a=>b} rules: at each position the longest key that
     * matches is replaced, and the text after it is matched next.
     */
    static UnaryOperator<String> mapping(List<String> rules) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String rule : rules) {
            int arrow = rule.indexOf("=>");
            if (arrow > 0) {
                map.put(rule.substring(0, arrow).trim(), rule.substring(arrow + 2).trim());
            }
        }
        // By first character, longest first: a position tries only the keys that can match there.
        Map<Character, List<String>> byFirst = new HashMap<>();
        map.keySet().stream().filter(key -> !key.isEmpty())
                .sorted(Comparator.comparingInt(String::length).reversed())
                .forEach(key -> byFirst.computeIfAbsent(key.charAt(0), first -> new ArrayList<>()).add(key));
        return value -> {
            StringBuilder out = new StringBuilder(value.length());
            int i = 0;
            while (i < value.length()) {
                String matched = null;
                for (String key : byFirst.getOrDefault(value.charAt(i), List.of())) {
                    if (value.startsWith(key, i)) {
                        matched = key;
                        break;
                    }
                }
                if (matched == null) {
                    out.append(value.charAt(i++));
                } else {
                    out.append(map.get(matched));
                    i += matched.length();
                }
            }
            return out.toString();
        };
    }

    /**
     * Folds each letter outside Basic Latin to its ASCII letter, where it has one, and each character whose
     * compatibility form is ASCII to that form.
     */
    static String fold(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                out.append(c);
                continue;
            }
            String special = FOLDED.get(c);
            if (special != null) {
                out.append(special);
                continue;
            }
            String decomposed = Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFD);
            char base = decomposed.charAt(0);
            // A letter with diacritics decomposes into its ASCII base and combining marks.
            if (base < 0x80 && decomposed.length() > 1) {
                out.append(base);
                continue;
            }
            String compatible = COMBINING_MARKS.matcher(Normalizer.normalize(String.valueOf(c),
                    Normalizer.Form.NFKD)).replaceAll("");
            out.append(!compatible.isEmpty() && compatible.chars().allMatch(ch -> ch < 0x80)
                    ? compatible : String.valueOf(c));
        }
        return out.toString();
    }

    /** Removes a leading French article and its apostrophe: {@code l'avion} is {@code avion}. */
    static String elide(String value) {
        return elide(value, ARTICLES);
    }

    private static String elide(String value, List<String> articles) {
        int apostrophe = indexOfApostrophe(value);
        if (apostrophe > 0 && articles.contains(value.substring(0, apostrophe).toLowerCase(Locale.ROOT))) {
            return value.substring(apostrophe + 1);
        }
        return value;
    }

    /**
     * Lucene's {@code GermanNormalizationFilter}: {@code ä}, {@code ö}, {@code ü} lose their umlaut, {@code ß} is
     * {@code ss}, and {@code ae}, {@code oe} and {@code ue} lose their {@code e}, but {@code ue} not after a vowel or
     * {@code q}.
     */
    static String german(String value) {
        StringBuilder out = new StringBuilder(value.length());
        // N: nothing pending; V: after a vowel, where "ue" stays; U: after a, o, or a u that may drop its e.
        char state = 'N';
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case 'a', 'o' -> {
                    out.append(c);
                    state = 'U';
                }
                case 'u' -> {
                    out.append(c);
                    state = state == 'N' ? 'U' : 'V';
                }
                case 'e' -> {
                    if (state != 'U') {
                        out.append(c);
                    }
                    state = 'V';
                }
                case 'i', 'q', 'y' -> {
                    out.append(c);
                    state = 'V';
                }
                case 'ä' -> {
                    out.append('a');
                    state = 'V';
                }
                case 'ö' -> {
                    out.append('o');
                    state = 'V';
                }
                case 'ü' -> {
                    out.append('u');
                    state = 'V';
                }
                case 'ß' -> {
                    out.append("ss");
                    state = 'N';
                }
                default -> {
                    out.append(c);
                    state = 'N';
                }
            }
        }
        return out.toString();
    }

    /**
     * Lucene's {@code ScandinavianNormalizationFilter} ({@code ä} and {@code ae} are {@code æ}, {@code ö},
     * {@code oe} and {@code oo} are {@code ø}, {@code aa} and {@code ao} are {@code å}) or, folding, its
     * {@code ScandinavianFoldingFilter} (each of those, and {@code å}, {@code æ}, {@code ø}, is {@code a} or
     * {@code o}).
     */
    static String scandinavian(String value, boolean folding) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            char lower = Character.toLowerCase(c);
            boolean upper = Character.isUpperCase(c);
            char next = i + 1 < value.length() ? Character.toLowerCase(value.charAt(i + 1)) : 0;
            char replaced;
            if (lower == 'a' && (next == 'a' || next == 'o')) {
                replaced = folding ? 'a' : 'å';
                i++;
            } else if (lower == 'a' && next == 'e') {
                replaced = folding ? 'a' : 'æ';
                i++;
            } else if (lower == 'o' && (next == 'e' || next == 'o')) {
                replaced = folding ? 'o' : 'ø';
                i++;
            } else {
                replaced = switch (lower) {
                    case 'ä' -> folding ? 'a' : 'æ';
                    case 'ö' -> folding ? 'o' : 'ø';
                    case 'å', 'æ' -> folding ? 'a' : lower;
                    case 'ø' -> folding ? 'o' : lower;
                    default -> 0;
                };
                if (replaced == 0) {
                    out.append(c);
                    continue;
                }
            }
            out.append(upper ? Character.toUpperCase(replaced) : replaced);
        }
        return out.toString();
    }

    /**
     * Lucene's {@code CJKWidthFilter}: full-width ASCII is plain ASCII, and half-width katakana is full-width. A
     * half-width sound mark ({@code U+FF9E}, {@code U+FF9F}) combines with the kana before it where the two have one
     * character ({@code U+FF76 U+FF9E} is {@code U+30AC}); nothing else in the text changes.
     */
    static String cjkWidth(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '\uff01' && c <= '\uff5e') {
                out.append((char) (c - 0xfee0));
            } else if ((c == '\uff9e' || c == '\uff9f') && !out.isEmpty()) {
                char mark = KANA[c - 0xff65];
                String combined = Normalizer.normalize("" + out.charAt(out.length() - 1) + mark, Normalizer.Form.NFC);
                if (combined.length() == 1) {
                    out.setCharAt(out.length() - 1, combined.charAt(0));
                } else {
                    out.append(mark);
                }
            } else if (c >= '\uff65' && c <= '\uff9f') {
                out.append(KANA[c - 0xff65]);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Lucene's {@code ArabicNormalizer}: alef with madda or hamza is alef, dotless yeh is yeh, teh marbuta is heh,
     * and tatweel and the short vowel marks go.
     */
    static String arabic(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case 'آ', 'أ', 'إ' -> out.append('ا');
                case 'ى' -> out.append('ي');
                case 'ة' -> out.append('ه');
                case 'ـ', 'ً', 'ٌ', 'ٍ', 'َ', 'ُ', 'ِ', 'ّ', 'ْ' -> {
                    // Removed.
                }
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Lucene's {@code PersianNormalizer}, which writes Persian letters in their Arabic forms: Farsi yeh and yeh barree
     * are yeh, keheh is kaf, heh with yeh and heh goal are heh, and hamza above goes.
     */
    static String persian(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\u06cc', '\u06d2' -> out.append('\u064a');
                case '\u06a9' -> out.append('\u0643');
                case '\u06c0', '\u06c1' -> out.append('\u0647');
                case '\u0654' -> {
                    // Removed.
                }
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static int indexOfApostrophe(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == '\'' || value.charAt(i) == '’') {
                return i;
            }
        }
        return -1;
    }

    private static String kind(Map<String, Object> component) {
        String type = String.valueOf(component.get("@odata.type"));
        return type.startsWith(TYPE_PREFIX) ? type.substring(TYPE_PREFIX.length()) : type;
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
}
