package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.search.SearchErrors.Refused;
import io.floci.az.services.search.SearchResourceCrud.Scope;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The synonym maps of the search services: the {@code /synonymmaps} operations of the data-plane spec
 * ({@code searchservice.json}).
 *
 * <pre>
 *   POST   /synonymmaps
 *   GET    /synonymmaps                   ($select)
 *   PUT    /synonymmaps('{name}')         (If-Match, If-None-Match)
 *   GET    /synonymmaps('{name}')
 *   DELETE /synonymmaps('{name}')         (If-Match, If-None-Match)
 * </pre>
 *
 * <p>A map holds its rules in the Apache Solr format, the only one the spec has: one rule a line, either equivalent
 * terms separated by commas ({@code wifi, internet}) or an explicit mapping ({@code motel, hostel => inn}). Lines
 * starting with {@code #} are comments. The answers, the codes and the texts of a missing map and of a rule with a
 * second {@code =>} are the ones the SDK test recordings show; the texts of the other refusals are floci-az's.
 *
 * <p>The maps share the {@code search} backend with the indexes. Their keys are {@code syn}, the cloud, the service
 * and the map, separated by null bytes. The quota of a tier is reported by {@code servicestats}, not enforced, and
 * neither are the limits on rules per map.
 */
@ApplicationScoped
public class SearchSynonymMaps {

    private static final String SOLR_FORMAT = "solr";
    private static final String MAPPING = "=>";
    /** A letter or a digit, which a term needs to analyze to a token whatever the tokenizer. */
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");
    /** A letter, which a term needs to analyze to a token under a letter tokenizer. */
    private static final Pattern LETTER = Pattern.compile("\\p{L}");
    /** Where Solr's line reader ends a line. */
    private static final Pattern LINE_END = Pattern.compile("\\r\\n|\\r|\\n");
    private static final String SYNTAX_CODE = "InvalidRequestParameter";
    private static final String SYNTAX_DETAIL_CODE = "InvalidSynonymMapSyntax";

    private final SearchResourceCrud crud;

    @Inject
    public SearchSynonymMaps(StorageFactory storageFactory) {
        this.crud = new SearchResourceCrud(storageFactory.create(SearchIndexes.STORE), new SearchResourceCrud.Kind(
                "syn", "synonymmaps", "synonym map", (scope, sent, existing) -> normalise(sent),
                (resource, apiVersion) -> resource,
                "No synonym map with the name '%1$s' was found in service '%2$s'.",
                "No synonymMap with the name '%1$s' was found in a service named '%2$s'.",
                (scope, written, name) -> { }, true));
    }

    /**
     * Serves a request under {@code /synonymmaps}.
     *
     * @param map        the map it names, or empty for the collection
     * @param rest       the path segments after the map
     * @param serviceUrl the service's URL as the caller addressed it, for the links in the answer
     */
    public Response handle(AzureRequest req, String cloud, String service, Optional<String> map,
                           List<String> rest, String serviceUrl) {
        if (map.isPresent() && !rest.isEmpty()) {
            return SearchErrors.notFound("This synonym map operation is not served: " + String.join("/", rest));
        }
        return crud.handle(req, new Scope(cloud, service, req.queryParams().get("api-version")), map, serviceUrl);
    }

    // ── For the data plane, the ARM service and the index sync ───────────────

    /** The rules of {@code map} in {@code service}, with the map's ETag, or empty when there is no such map. */
    public Optional<Rules> find(String cloud, String service, String map) {
        return crud.find(cloud, service, map)
                .map(entry -> new Rules((String) entry.resource().get("synonyms"), entry.etag()));
    }

    /** A map's ETag alone, read without decoding its rules: what a query compares with what was built. */
    public Optional<String> etag(String cloud, String service, String map) {
        return crud.etag(cloud, service, map);
    }

    /**
     * A map's rules and its ETag.
     *
     * @param synonyms the rules in the Solr format, as they were sent
     */
    public record Rules(String synonyms, String etag) {
    }

    /** How many synonym maps {@code service} has. */
    public int count(String cloud, String service) {
        return crud.count(cloud, service);
    }

    /** Forgets the synonym maps of {@code service} in {@code cloud}: its ARM resource was deleted. */
    public void deleteAll(String cloud, String service) {
        crud.deleteAll(cloud, service);
    }

    /** Forgets every synonym map: {@code POST /_floci/state/reset}. */
    public void clear() {
        crud.clear();
    }

    // ── Validation ───────────────────────────────────────────────────────────

    /**
     * The map as it is stored and answered: {@code name}, {@code format}, {@code synonyms}, {@code encryptionKey}.
     * {@link SearchResourceCrud} has checked the name.
     */
    private static Map<String, Object> normalise(Map<String, Object> body) {
        if (!(body.get("format") instanceof String format) || !SOLR_FORMAT.equals(format)) {
            throw Refused.invalid("The synonym map format must be 'solr'.");
        }
        if (body.get("synonyms") != null && !(body.get("synonyms") instanceof String)) {
            throw Refused.cannotConvert(body.get("synonyms"), "Edm.String");
        }
        if (!(body.get("synonyms") instanceof String synonyms)) {
            throw refuse("The synonym map needs 'synonyms', its rules in the Solr format.");
        }
        if (body.get("encryptionKey") != null && !(body.get("encryptionKey") instanceof Map<?, ?>)) {
            throw Refused.invalid("'encryptionKey' must be an object.");
        }
        checkSyntax(synonyms);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", body.get("name"));
        map.put("format", SOLR_FORMAT);
        map.put("synonyms", synonyms);
        map.put("encryptionKey", body.get("encryptionKey"));
        return map;
    }

    /**
     * Refuses a rule Solr's parser would not read: more than one {@code =>} (in Azure's words), or a term that is
     * only blanks (in floci-az's). As in Solr, a backslash escapes the next character, a line starting with
     * {@code #} is a comment, and empty parts are skipped, so {@code a,,b} is {@code a, b}. A blank line is skipped
     * too; Solr would refuse it, so it is left out of what Solr reads.
     */
    static void checkSyntax(String synonyms) {
        Optional<SyntaxProblem> problem = syntaxProblem(synonyms);
        if (problem.isPresent()) {
            throw syntaxError(problem.get().line(), problem.get().rule(), problem.get().reason());
        }
    }

    /** A rule Solr's parser would refuse: its line, counted from 1, the rule, and why. */
    record SyntaxProblem(int line, String rule, String reason) {
    }

    /**
     * The first rule Solr's parser would refuse, as its line number, the rule and the reason, or empty. Lines end as
     * Solr's reader ends them: at {@code \r\n}, {@code \n} or a lone {@code \r}.
     */
    static Optional<SyntaxProblem> syntaxProblem(String synonyms) {
        String[] lines = LINE_END.split(synonyms, -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            List<String> sides = split(line, MAPPING);
            if (sides.size() > 2) {
                return Optional.of(new SyntaxProblem(i + 1, line,
                        "Only one explicit mapping (=>) can be specified in a synonym rule."));
            }
            List<String> terms = new ArrayList<>();
            if (sides.size() == 2) {
                terms.addAll(split(sides.get(0), ","));
                terms.addAll(split(sides.get(1), ","));
            } else {
                terms.addAll(split(line, ","));
            }
            if (terms.stream().anyMatch(String::isBlank)) {
                return Optional.of(new SyntaxProblem(i + 1, line, "A synonym rule cannot have an empty term."));
            }
        }
        return Optional.empty();
    }

    /**
     * Rules as Solr's parser can load them, from rules {@link #checkSyntax} accepted. Blank lines go, which it would
     * refuse, and so do terms without a letter or a digit ({@code &}, {@code -}): the field's tokenizer may break
     * them into no token at all, and Solr then refuses the whole file, so no search of the index would run. A rule
     * left with nothing to map goes too. Every other line is kept as it was sent.
     */
    static List<String> solrLines(String synonyms) {
        return solrLines(synonyms, false);
    }

    /**
     * The same, for a field whose rules a letter tokenizer reads ({@code simple}, {@code stop}, {@code letter},
     * {@code lowercase}): a term needs a letter, as digits alone analyze to no token there.
     */
    static List<String> solrLines(String synonyms, boolean lettersOnly) {
        return solrLines(synonyms, lettersOnly, UnaryOperator.identity());
    }

    /** The same, with each term first passed through {@code charFilters} (see the next). */
    static List<String> solrLines(String synonyms, boolean lettersOnly, UnaryOperator<String> charFilters) {
        Pattern word = lettersOnly ? LETTER : WORD;
        return solrLines(synonyms, term -> word.matcher(term).find(), charFilters);
    }

    /**
     * The same, keeping a term only when {@code yieldsToken}, the field's tokenizer leaves a token of it, and with
     * each term first passed through {@code charFilters}, the field's char filters: the field's text
     * passes through them before its tokenizer, and so must the rules, or a rule would name tokens the field never
     * has. A term they change is written escaped, so a comma or an arrow they make stays inside it.
     */
    static List<String> solrLines(String synonyms, Predicate<String> yieldsToken, UnaryOperator<String> charFilters) {
        boolean filtering = charFilters != UnaryOperator.<String>identity();
        List<String> lines = new ArrayList<>();
        for (String line : LINE_END.split(synonyms)) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("#")) {
                lines.add(line);
                continue;
            }
            List<String> sides = split(line, MAPPING);
            List<List<String>> kept = new ArrayList<>();
            boolean dropped = false;
            boolean changed = false;
            for (String side : sides) {
                List<String> terms = new ArrayList<>();
                for (String term : split(side, ",")) {
                    String trimmed = term.trim();
                    String filtered = filtering ? escape(charFilters.apply(unescape(trimmed))) : trimmed;
                    changed |= !filtered.equals(trimmed);
                    if (yieldsToken.test(unescape(filtered))) {
                        terms.add(filtered);
                    } else {
                        dropped = true;
                    }
                }
                kept.add(terms);
            }
            if (!dropped && !changed) {
                lines.add(line);
            } else if (kept.stream().noneMatch(List::isEmpty)) {
                lines.add(String.join(" => ", kept.stream().map(terms -> String.join(", ", terms)).toList()));
            }
        }
        return lines;
    }

    /** A term as Solr's parser reads it: each backslash escape is the character it escapes. */
    private static String unescape(String term) {
        StringBuilder out = new StringBuilder(term.length());
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c == '\\' && i + 1 < term.length()) {
                c = term.charAt(++i);
            }
            out.append(c);
        }
        return out.toString();
    }

    /** A term written so Solr's parser reads it back whole: a backslash before each character it would split on. */
    private static String escape(String term) {
        StringBuilder out = new StringBuilder(term.length());
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c == '\\' || c == ',' || c == '=' || c == '>') {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * {@code text} split on each {@code separator} that no backslash escapes, as Solr's parser splits it: the parts
     * keep their escapes, and empty parts are left out.
     */
    private static List<String> split(String text, String separator) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            if (text.startsWith(separator, i)) {
                if (!part.isEmpty()) {
                    parts.add(part.toString());
                    part.setLength(0);
                }
                i += separator.length();
                continue;
            }
            char c = text.charAt(i++);
            part.append(c);
            if (c == '\\' && i < text.length()) {
                part.append(text.charAt(i++));
            }
        }
        if (!part.isEmpty()) {
            parts.add(part.toString());
        }
        return parts;
    }

    private static Refused syntaxError(int line, String rule, String reason) {
        String message = "Syntax error in line " + line + ": '" + rule + "'. " + reason;
        return Refused.error(400, SYNTAX_CODE, message, SYNTAX_DETAIL_CODE, message);
    }

    private static Refused refuse(String detail) {
        return Refused.notAllowed(detail);
    }
}
