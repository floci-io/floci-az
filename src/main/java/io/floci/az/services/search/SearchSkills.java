package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import io.floci.az.services.search.SearchDocuments.Refused;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs a skillset over one document's enrichment tree, as Learn describes skillsets: each skill runs once per node
 * its {@code context} names ({@code /document}, or {@code /document/pages/*} for each page), reads its inputs from
 * paths in the tree or {@code =} expressions, and adds its outputs under that node by their {@code targetName}.
 * Skills run in the order their inputs need, then in the order they are listed.
 *
 * <p>The skills floci-az runs, deterministically and offline:
 * <ul>
 *   <li>{@code SplitSkill}: {@code pages} of at most {@code maximumPageLength} characters (default 5000), cut at
 *       sentence and then word ends, with {@code pageOverlapLength} and {@code maximumPagesToTake}; or
 *       {@code sentences}. A {@code unit} of {@code azureOpenAITokens} counts words instead of characters.</li>
 *   <li>{@code MergeSkill}, {@code ShaperSkill} and {@code ConditionalSkill}.</li>
 *   <li>{@code AzureOpenAIEmbeddingSkill}: the vectorizer's mock embedding, or the configured endpoint in
 *       {@code proxy} mode; {@code dimensions}, else the model's (1536, or 3072 for text-embedding-3-large).</li>
 *   <li>{@code WebApiSkill}: called at its {@code uri}, in batches of {@code batchSize}.</li>
 * </ul>
 * Any other skill is skipped: its outputs are missing, and the run has a warning.
 */
@ApplicationScoped
public class SearchSkills {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TYPE = "@odata.type";
    private static final String SPLIT = "#Microsoft.Skills.Text.SplitSkill";
    private static final String MERGE = "#Microsoft.Skills.Text.MergeSkill";
    private static final String SHAPER = "#Microsoft.Skills.Util.ShaperSkill";
    private static final String CONDITIONAL = "#Microsoft.Skills.Util.ConditionalSkill";
    private static final String EMBEDDING = "#Microsoft.Skills.Text.AzureOpenAIEmbeddingSkill";
    private static final String WEB_API = "#Microsoft.Skills.Custom.WebApiSkill";
    static final Set<String> RUN = Set.of(SPLIT, MERGE, SHAPER, CONDITIONAL, EMBEDDING, WEB_API);
    private static final int DEFAULT_PAGE_LENGTH = 5000;
    private static final int DEFAULT_WEB_API_BATCH = 1000;
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?\\u3002])\\s+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern REFERENCE = Pattern.compile("\\$\\(([^)]*)\\)");

    /** A skill could not run on a document: the document fails with this message. */
    static final class SkillFailed extends RuntimeException {

        private final String skill;

        SkillFailed(String skill, String message) {
            super(message, null, false, false);
            this.skill = skill;
        }

        String skill() {
            return skill;
        }
    }

    /** A warning a skill gives for one document. */
    record Warning(String skill, String message) {
    }

    /** One document an index projection writes to its index. */
    record Projected(String targetIndex, String keySuffix, Map<String, Object> document) {
    }

    private final SearchVectorizer vectorizer;

    @Inject
    public SearchSkills(SearchVectorizer vectorizer) {
        this.vectorizer = vectorizer;
    }

    // ── The enrichment tree ──────────────────────────────────────────────────

    /**
     * A node of the enrichment tree: a value from the source or a skill, and the annotations skills added under it.
     * A node whose value is an object or an array has a child per property or an item per element, made as they are
     * first read.
     */
    static final class Node {

        private final Object value;
        private final Map<String, Node> children = new LinkedHashMap<>();
        private List<Node> items;

        Node(Object value) {
            this.value = value;
        }

        Node child(String name) {
            Node child = children.get(name);
            if (child == null && value instanceof Map<?, ?> map && map.containsKey(name)) {
                child = new Node(map.get(name));
                children.put(name, child);
            }
            return child;
        }

        void put(String name, Object annotation) {
            children.put(name, new Node(annotation));
        }

        List<Node> items() {
            if (items == null) {
                items = new ArrayList<>();
                if (value instanceof List<?> list) {
                    list.forEach(element -> items.add(new Node(element)));
                }
            }
            return items;
        }

        /** The node's value, with the annotations under an object node as its properties. */
        Object read() {
            if (value instanceof List<?> && items != null) {
                return items.stream().map(Node::read).toList();
            }
            if (value instanceof Map<?, ?> map || value == null && !children.isEmpty()) {
                Map<String, Object> merged = new LinkedHashMap<>();
                if (value instanceof Map<?, ?> source) {
                    source.forEach((name, property) -> merged.put(String.valueOf(name), property));
                }
                children.forEach((name, child) -> merged.put(name, child.read()));
                return merged;
            }
            return value;
        }
    }

    /** The root of a document's tree: {@code /document} holds the source document. */
    static Node tree(Map<String, Object> document) {
        Node root = new Node(null);
        root.children.put("document", new Node(new LinkedHashMap<>(document)));
        return root;
    }

    /**
     * A node a context names, with the nodes on its path: {@code chain.get(k)} is reached after {@code k} segments,
     * and {@code positions} are the element numbers taken at each {@code *}.
     */
    record Instance(List<String> segments, List<Node> chain, List<Integer> positions) {

        Node node() {
            return chain.getLast();
        }
    }

    static List<String> segments(String path) {
        return Arrays.stream(path.split("/")).filter(segment -> !segment.isEmpty()).toList();
    }

    private static Instance rootInstance(Node root) {
        return new Instance(List.of(), List.of(root), List.of());
    }

    /** The instances {@code path} names, from {@code from}: the part they share is the node {@code from} is at. */
    static List<Instance> instances(Instance from, String path) {
        List<String> wanted = segments(path);
        int shared = shared(from.segments(), wanted);
        List<Instance> found = new ArrayList<>();
        expand(new Instance(wanted.subList(0, shared), from.chain().subList(0, shared + 1),
                from.positions().subList(0, stars(wanted.subList(0, shared)))), wanted, found);
        return found;
    }

    private static void expand(Instance at, List<String> wanted, List<Instance> found) {
        if (at.segments().size() == wanted.size()) {
            found.add(at);
            return;
        }
        String segment = wanted.get(at.segments().size());
        List<String> segments = new ArrayList<>(at.segments());
        segments.add(segment);
        if ("*".equals(segment)) {
            List<Node> items = at.node().items();
            for (int i = 0; i < items.size(); i++) {
                List<Node> chain = new ArrayList<>(at.chain());
                chain.add(items.get(i));
                List<Integer> positions = new ArrayList<>(at.positions());
                positions.add(i);
                expand(new Instance(segments, chain, positions), wanted, found);
            }
            return;
        }
        Node child = at.node().child(segment);
        if (child != null) {
            List<Node> chain = new ArrayList<>(at.chain());
            chain.add(child);
            expand(new Instance(segments, chain, at.positions()), wanted, found);
        }
    }

    private static int shared(List<String> bound, List<String> wanted) {
        int shared = 0;
        while (shared < bound.size() && shared < wanted.size() && bound.get(shared).equals(wanted.get(shared))) {
            shared++;
        }
        return shared;
    }

    private static int stars(List<String> segments) {
        return (int) segments.stream().filter("*"::equals).count();
    }

    /** The value at {@code path} as seen from {@code from}; a {@code *} past their shared part gives an array. */
    static Object value(Instance from, String path) {
        List<String> wanted = segments(path);
        int shared = shared(from.segments(), wanted);
        return read(from.chain().get(shared), wanted.subList(shared, wanted.size()));
    }

    private static Object read(Node node, List<String> rest) {
        if (rest.isEmpty()) {
            return node.read();
        }
        if ("*".equals(rest.getFirst())) {
            List<Object> values = new ArrayList<>();
            for (Node item : node.items()) {
                values.add(read(item, rest.subList(1, rest.size())));
            }
            return values;
        }
        Node child = node.child(rest.getFirst());
        return child == null ? null : read(child, rest.subList(1, rest.size()));
    }

    /** The value at an absolute path of a document's tree. */
    static Object value(Node root, String path) {
        return value(rootInstance(root), path);
    }

    // ── Running a skillset ───────────────────────────────────────────────────

    /** The skills of a skillset floci-az does not run, for the run's warnings. */
    static List<Map<String, Object>> skipped(Map<String, Object> skillset) {
        return skills(skillset).stream().filter(skill -> !RUN.contains(skill.get(TYPE))).toList();
    }

    /**
     * Runs the skills of {@code skillset} over a document's tree.
     *
     * @return the warnings the skills gave
     * @throws SkillFailed when a skill fails on the document
     */
    List<Warning> run(Map<String, Object> skillset, Node root) {
        return run(plan(skillset), root);
    }

    /** The skills of a skillset that floci-az runs, in the order they run: worked out once for a whole run. */
    static List<Map<String, Object>> plan(Map<String, Object> skillset) {
        return ordered(skills(skillset)).stream().filter(skill -> RUN.contains(skill.get(TYPE))).toList();
    }

    /**
     * Runs the skills of a {@link #plan} over a document's tree.
     *
     * @return the warnings the skills gave
     * @throws SkillFailed when a skill fails on the document
     */
    List<Warning> run(List<Map<String, Object>> plan, Node root) {
        List<Warning> warnings = new ArrayList<>();
        for (Map<String, Object> skill : plan) {
            String context = skill.get("context") instanceof String text ? text : "/document";
            List<Instance> instances = instances(rootInstance(root), context);
            if (WEB_API.equals(skill.get(TYPE))) {
                webApi(skill, instances, warnings);
                continue;
            }
            for (Instance instance : instances) {
                Map<String, Object> inputs = inputs(skill, instance);
                Map<String, Object> outputs = runOne(skill, inputs, warnings);
                assign(skill, instance, outputs);
            }
        }
        return warnings;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> skills(Map<String, Object> skillset) {
        return skillset.get("skills") instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    /**
     * The skills in an order where each runs after the skills whose outputs it reads, otherwise as listed; a cycle
     * leaves the rest as listed.
     */
    static List<Map<String, Object>> ordered(List<Map<String, Object>> skills) {
        List<Map<String, Object>> pending = new ArrayList<>(skills);
        List<Map<String, Object>> ordered = new ArrayList<>();
        while (!pending.isEmpty()) {
            Map<String, Object> ready = null;
            for (Map<String, Object> skill : pending) {
                Set<String> reads = reads(skill);
                boolean waits = pending.stream().filter(other -> other != skill)
                        .flatMap(other -> outputPaths(other).stream())
                        .anyMatch(output -> reads.stream().anyMatch(read -> under(read, output)));
                if (!waits) {
                    ready = skill;
                    break;
                }
            }
            if (ready == null) {
                ordered.addAll(pending);
                break;
            }
            ordered.add(ready);
            pending.remove(ready);
        }
        return ordered;
    }

    private static boolean under(String path, String prefix) {
        List<String> read = segments(path);
        List<String> output = segments(prefix);
        return read.size() >= output.size() && read.subList(0, output.size()).equals(output);
    }

    private static Set<String> reads(Map<String, Object> skill) {
        Set<String> reads = new LinkedHashSet<>();
        collectReads(skill.get("inputs"), reads);
        return reads;
    }

    private static void collectReads(Object inputs, Set<String> reads) {
        if (!(inputs instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            Map<String, Object> input = SearchDataSources.map(item);
            if (input.get("source") instanceof String source) {
                if (source.startsWith("=")) {
                    Matcher reference = REFERENCE.matcher(source);
                    while (reference.find()) {
                        reads.add(reference.group(1));
                    }
                } else {
                    reads.add(source);
                }
            }
            if (input.get("sourceContext") instanceof String context) {
                reads.add(context);
            }
            collectReads(input.get("inputs"), reads);
        }
    }

    private static List<String> outputPaths(Map<String, Object> skill) {
        String context = skill.get("context") instanceof String text ? text : "/document";
        List<String> paths = new ArrayList<>();
        if (skill.get("outputs") instanceof List<?> outputs) {
            for (Object item : outputs) {
                Object target = SearchDataSources.map(item).get("targetName");
                if (target instanceof String name) {
                    paths.add(context.replaceAll("/+$", "") + "/" + name);
                }
            }
        }
        return paths;
    }

    /** A skill's inputs for one instance of its context, by name. */
    private static Map<String, Object> inputs(Map<String, Object> skill, Instance instance) {
        return inputValues(skill.get("inputs"), instance);
    }

    private static Map<String, Object> inputValues(Object definitions, Instance instance) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (!(definitions instanceof List<?> list)) {
            return values;
        }
        for (Object item : list) {
            Map<String, Object> input = SearchDataSources.map(item);
            String name = String.valueOf(input.get("name"));
            if (input.get("source") instanceof String source) {
                values.put(name, source.startsWith("=") ? new Expression(source.substring(1), instance).evaluate()
                        : value(instance, source));
            } else if (input.get("inputs") instanceof List<?> nested && !nested.isEmpty()) {
                if (input.get("sourceContext") instanceof String context) {
                    List<Object> shaped = new ArrayList<>();
                    for (Instance inner : instances(instance, context)) {
                        shaped.add(inputValues(nested, inner));
                    }
                    values.put(name, shaped);
                } else {
                    values.put(name, inputValues(nested, instance));
                }
            }
        }
        return values;
    }

    /** Puts a skill's outputs under the node of its context, by each output's {@code targetName}. */
    private static void assign(Map<String, Object> skill, Instance instance, Map<String, Object> outputs) {
        if (!(skill.get("outputs") instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            Map<String, Object> output = SearchDataSources.map(item);
            String name = String.valueOf(output.get("name"));
            if (outputs.containsKey(name)) {
                String target = output.get("targetName") instanceof String text ? text : name;
                instance.node().put(target, outputs.get(name));
            }
        }
    }

    private Map<String, Object> runOne(Map<String, Object> skill, Map<String, Object> inputs,
                                       List<Warning> warnings) {
        String name = String.valueOf(skill.get("name"));
        Map<String, Object> outputs = new HashMap<>();
        switch (String.valueOf(skill.get(TYPE))) {
            case SPLIT -> {
                if (inputs.get("text") instanceof String text) {
                    outputs.put("textItems", split(skill, text));
                } else {
                    warnings.add(missing(name, "text"));
                }
            }
            case MERGE -> outputs.put("mergedText", merge(skill, inputs));
            case SHAPER -> outputs.put("output", new LinkedHashMap<>(inputs));
            case CONDITIONAL -> outputs.put("output", truthy(inputs.get("condition")) ? inputs.get("whenTrue")
                    : inputs.get("whenFalse"));
            case EMBEDDING -> {
                if (inputs.get("text") instanceof String text && !text.isBlank()) {
                    outputs.put("embedding", embed(skill, text));
                } else {
                    warnings.add(missing(name, "text"));
                }
            }
            default -> {
                // Skills floci-az does not run are left out before this.
            }
        }
        return outputs;
    }

    private static Warning missing(String skill, String input) {
        return new Warning(skill, "Could not execute skill because one or more skill input was invalid: the input '"
                + input + "' is missing or not a string.");
    }

    // ── The skills ───────────────────────────────────────────────────────────

    /**
     * {@code SplitSkill}: {@code pages} or {@code sentences}. A page is cut at a sentence end where one fits, else at
     * a word end, else where it must be; it starts with the last {@code pageOverlapLength} characters of the page
     * before it.
     */
    static List<String> split(Map<String, Object> skill, String text) {
        boolean words = "azureOpenAITokens".equals(skill.get("unit"));
        if ("sentences".equals(skill.get("textSplitMode"))) {
            return Arrays.stream(SENTENCE_END.split(text.trim())).filter(sentence -> !sentence.isBlank()).toList();
        }
        int max = skill.get("maximumPageLength") instanceof Number number && number.intValue() > 0
                ? number.intValue() : DEFAULT_PAGE_LENGTH;
        int overlap = skill.get("pageOverlapLength") instanceof Number number ? Math.max(0, number.intValue()) : 0;
        int take = skill.get("maximumPagesToTake") instanceof Number number && number.intValue() > 0
                ? number.intValue() : Integer.MAX_VALUE;
        // The skillset keeps the overlap under half a page, so each page moves on by at least half a page.
        int under = Math.min(overlap, (max - 1) / 2);
        return words ? splitWords(text, max, under, take) : splitCharacters(text, max, under, take);
    }

    private static List<String> splitCharacters(String text, int max, int overlap, int take) {
        List<String> pages = new ArrayList<>();
        int start = 0;
        String trimmed = text.strip();
        while (start < trimmed.length() && pages.size() < take) {
            int end = Math.min(trimmed.length(), start + max);
            if (end < trimmed.length()) {
                int cut = lastBreak(trimmed, start, end, true);
                if (cut <= start) {
                    cut = lastBreak(trimmed, start, end, false);
                }
                end = cut > start ? cut : end;
            }
            String page = trimmed.substring(start, end).strip();
            if (!page.isEmpty()) {
                pages.add(page);
            }
            if (end >= trimmed.length()) {
                break;
            }
            int next = overlap > 0 ? Math.max(start + 1, end - overlap) : end;
            while (next < trimmed.length() && Character.isWhitespace(trimmed.charAt(next))) {
                next++;
            }
            start = next;
        }
        return pages;
    }

    /** The end of the last sentence (or word) that ends between {@code start} and {@code end}. */
    private static int lastBreak(String text, int start, int end, boolean sentence) {
        for (int i = end; i > start; i--) {
            char before = text.charAt(i - 1);
            boolean atBreak = i == text.length() || Character.isWhitespace(text.charAt(i));
            if (atBreak && (!sentence || before == '.' || before == '!' || before == '?' || before == '。')) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> splitWords(String text, int max, int overlap, int take) {
        List<String> words = Arrays.stream(WHITESPACE.split(text.strip())).filter(word -> !word.isEmpty()).toList();
        List<String> pages = new ArrayList<>();
        int start = 0;
        while (start < words.size() && pages.size() < take) {
            int end = Math.min(words.size(), start + max);
            pages.add(String.join(" ", words.subList(start, end)));
            if (end >= words.size()) {
                break;
            }
            start = overlap > 0 ? Math.max(start + 1, end - overlap) : end;
        }
        return pages;
    }

    /**
     * {@code MergeSkill}: the items inserted into the text at their offsets, each between {@code insertPreTag} and
     * {@code insertPostTag} (a space each by default); with no offsets, appended in order.
     */
    private static String merge(Map<String, Object> skill, Map<String, Object> inputs) {
        String text = inputs.get("text") instanceof String sent ? sent : "";
        String pre = skill.get("insertPreTag") instanceof String tag ? tag : " ";
        String post = skill.get("insertPostTag") instanceof String tag ? tag : " ";
        List<?> items = inputs.get("itemsToInsert") instanceof List<?> list ? list : List.of();
        List<?> offsets = inputs.get("offsets") instanceof List<?> list ? list : List.of();
        StringBuilder merged = new StringBuilder(text);
        int shift = 0;
        for (int i = 0; i < items.size(); i++) {
            String insert = pre + (items.get(i) == null ? "" : items.get(i)) + post;
            if (i < offsets.size() && offsets.get(i) instanceof Number offset) {
                int at = Math.max(0, Math.min(merged.length(), offset.intValue() + shift));
                merged.insert(at, insert);
                shift += insert.length();
            } else {
                merged.append(insert);
            }
        }
        return merged.toString();
    }

    private List<Double> embed(Map<String, Object> skill, String text) {
        int dimensions = skill.get("dimensions") instanceof Number number && number.intValue() > 0
                ? number.intValue() : modelDimensions(skill.get("modelName"));
        try {
            return vectorizer.embedForSkill(skill, text, dimensions);
        } catch (Refused refused) {
            throw new SkillFailed(String.valueOf(skill.get("name")), "Could not execute skill: "
                    + SearchDocuments.errorMessage(refused.response()));
        }
    }

    /** The dimensions of an Azure OpenAI embedding model: 3072 for text-embedding-3-large, else 1536. */
    static int modelDimensions(Object model) {
        return "text-embedding-3-large".equals(model) ? 3072 : 1536;
    }

    /**
     * {@code WebApiSkill}: the instances' inputs as records {@code "0"}, {@code "1"} and on, in batches of
     * {@code batchSize}; each record's {@code data} gives its outputs, and its {@code errors} fail the document.
     */
    private void webApi(Map<String, Object> skill, List<Instance> instances, List<Warning> warnings) {
        String name = String.valueOf(skill.get("name"));
        int batchSize = skill.get("batchSize") instanceof Number number && number.intValue() > 0
                ? number.intValue() : DEFAULT_WEB_API_BATCH;
        String method = skill.get("httpMethod") instanceof String text ? text.toUpperCase(Locale.ROOT) : "POST";
        Map<String, String> headers = new LinkedHashMap<>();
        SearchDataSources.map(skill.get("httpHeaders")).forEach((header, value) -> {
            if (value != null) {
                headers.put(header, String.valueOf(value));
            }
        });
        for (int start = 0; start < instances.size(); start += batchSize) {
            List<Instance> batch = instances.subList(start, Math.min(instances.size(), start + batchSize));
            List<Map<String, Object>> records = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("recordId", Integer.toString(i));
                record.put("data", inputs(skill, batch.get(i)));
                records.add(record);
            }
            JsonNode answer;
            try {
                answer = vectorizer.webApiSkill(String.valueOf(skill.get("uri")), method, headers,
                        Map.of("values", records), SearchVectorizer.duration(skill.get("timeout")));
            } catch (Refused refused) {
                throw new SkillFailed(name, "Could not execute skill because the Web Api request failed: "
                        + SearchDocuments.errorMessage(refused.response()).replace("Could not complete vectorization"
                        + " action. ", ""));
            }
            if (!answer.path("values").isArray()) {
                throw new SkillFailed(name, "Could not execute skill because the Web Api response has no 'values'"
                        + " array.");
            }
            Map<String, JsonNode> byRecord = new HashMap<>();
            for (JsonNode value : answer.path("values")) {
                if (byRecord.put(value.path("recordId").asString(""), value) != null) {
                    throw new SkillFailed(name, "Could not execute skill because the Web Api response has more than"
                            + " one record with recordId '" + value.path("recordId").asString("") + "'.");
                }
            }
            for (int i = 0; i < batch.size(); i++) {
                JsonNode value = byRecord.get(Integer.toString(i));
                if (value == null) {
                    throw new SkillFailed(name, "Could not execute skill because the Web Api response has no record"
                            + " with recordId '" + i + "'.");
                }
                for (JsonNode error : value.path("errors")) {
                    throw new SkillFailed(name, "Could not execute skill: " + message(error));
                }
                for (JsonNode warning : value.path("warnings")) {
                    warnings.add(new Warning(name, message(warning)));
                }
                JsonNode data = value.path("data");
                if (!data.isMissingNode() && !data.isNull() && !data.isObject()) {
                    throw new SkillFailed(name, "Could not execute skill because the Web Api response's record '" + i
                            + "' has a 'data' that is not an object.");
                }
                Map<String, Object> outputs = data.isObject()
                        ? SearchDataSources.map(MAPPER.convertValue(data, Map.class)) : Map.of();
                assign(skill, batch.get(i), outputs);
            }
        }
    }

    private static String message(JsonNode problem) {
        return problem.isString() ? problem.asString() : problem.path("message").asString(problem.toString());
    }

    // ── Index projections ────────────────────────────────────────────────────

    /**
     * The documents a skillset's {@code indexProjections} write: per selector, one per node of its
     * {@code sourceContext}, with its {@code mappings} and the parent's key in {@code parentKeyFieldName}. Each has a
     * key suffix of floci-az's own, made of the context's last named segment and the element numbers, which the
     * indexer appends to the parent's key.
     */
    static List<Projected> project(Map<String, Object> skillset, Node root, String parentKey) {
        Map<String, Object> projections = SearchDataSources.map(skillset.get("indexProjections"));
        List<Projected> projected = new ArrayList<>();
        if (!(projections.get("selectors") instanceof List<?> selectors)) {
            return projected;
        }
        Set<String> labelled = new HashSet<>();
        for (int at = 0; at < selectors.size(); at++) {
            Map<String, Object> selector = SearchDataSources.map(selectors.get(at));
            String context = String.valueOf(selector.get("sourceContext"));
            List<String> named = segments(context).stream().filter(segment -> !"*".equals(segment)).toList();
            String label = named.isEmpty() ? "item" : named.getLast();
            // A second selector into the same index from a context of the same name keys its rows apart.
            if (!labelled.add(selector.get("targetIndexName") + "\0" + label)) {
                label = label + "-" + (at + 1);
            }
            for (Instance instance : instances(rootInstance(root), context)) {
                Map<String, Object> document = inputValues(selector.get("mappings"), instance);
                document.put(String.valueOf(selector.get("parentKeyFieldName")), parentKey);
                String suffix = label + "_" + String.join("_", instance.positions().stream().map(String::valueOf)
                        .toList());
                projected.add(new Projected(String.valueOf(selector.get("targetIndexName")), suffix, document));
            }
        }
        return projected;
    }

    /** Whether the skillset projects documents into other indexes. */
    static boolean projects(Map<String, Object> skillset) {
        return SearchDataSources.map(skillset.get("indexProjections")).get("selectors") instanceof List<?> selectors
                && !selectors.isEmpty();
    }

    /** Whether the projections leave the parent documents out of the indexer's own target index. */
    static boolean skipsParents(Map<String, Object> skillset) {
        Map<String, Object> parameters = SearchDataSources.map(SearchDataSources.map(
                skillset.get("indexProjections")).get("parameters"));
        return "skipIndexingParentDocuments".equals(parameters.get("projectionMode"));
    }

    // ── Expressions ──────────────────────────────────────────────────────────

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if (value instanceof String text) {
            return !text.isEmpty() && !"false".equalsIgnoreCase(text);
        }
        return value != null;
    }

    /**
     * An expression of a {@code =} input, as Learn describes them for the conditional skill: {@code $(path)}
     * references, string, number, {@code true}, {@code false} and {@code null} literals, and the arithmetic,
     * comparison and logical operators, with parentheses.
     */
    static final class Expression {

        private final String text;
        private final Instance instance;
        private int at;

        Expression(String text, Instance instance) {
            this.text = text;
            this.instance = instance;
        }

        Object evaluate() {
            Object value = or();
            blanks();
            if (at < text.length()) {
                throw new SkillFailed(null, "The expression '" + text + "' cannot be read at '" + text.substring(at)
                        + "'.");
            }
            return value;
        }

        private Object or() {
            Object left = and();
            while (take("||")) {
                Object right = and();
                left = truthy(left) || truthy(right);
            }
            return left;
        }

        private Object and() {
            Object left = equality();
            while (take("&&")) {
                Object right = equality();
                left = truthy(left) && truthy(right);
            }
            return left;
        }

        private Object equality() {
            Object left = comparison();
            while (true) {
                if (take("==")) {
                    left = same(left, comparison());
                } else if (take("!=")) {
                    left = !same(left, comparison());
                } else {
                    return left;
                }
            }
        }

        private Object comparison() {
            Object left = additive();
            while (true) {
                String operator = take("<=") ? "<=" : take(">=") ? ">=" : take("<") ? "<" : take(">") ? ">" : null;
                if (operator == null) {
                    return left;
                }
                Object right = additive();
                int compared = compare(left, right);
                left = switch (operator) {
                    case "<=" -> compared <= 0;
                    case ">=" -> compared >= 0;
                    case "<" -> compared < 0;
                    default -> compared > 0;
                };
            }
        }

        private Object additive() {
            Object left = multiplicative();
            while (true) {
                if (take("+")) {
                    Object right = multiplicative();
                    left = left instanceof String || right instanceof String
                            ? Objects.toString(left, "") + Objects.toString(right, "") : number(left) + number(right);
                } else if (take("-")) {
                    left = number(left) - number(multiplicative());
                } else {
                    return left;
                }
            }
        }

        private Object multiplicative() {
            Object left = unary();
            while (true) {
                if (take("*")) {
                    left = number(left) * number(unary());
                } else if (take("/")) {
                    left = number(left) / number(unary());
                } else if (take("%")) {
                    left = number(left) % number(unary());
                } else {
                    return left;
                }
            }
        }

        private Object unary() {
            if (take("!")) {
                return !truthy(unary());
            }
            if (take("-")) {
                return -number(unary());
            }
            return primary();
        }

        private Object primary() {
            blanks();
            if (take("(")) {
                Object value = or();
                expect(")");
                return value;
            }
            if (take("$(")) {
                int close = text.indexOf(')', at);
                if (close < 0) {
                    throw new SkillFailed(null, "The expression '" + text + "' has a '$(' without its ')'.");
                }
                String path = text.substring(at, close).trim();
                at = close + 1;
                return value(instance, path);
            }
            if (at < text.length() && (text.charAt(at) == '\'' || text.charAt(at) == '"')) {
                char quote = text.charAt(at++);
                StringBuilder literal = new StringBuilder();
                while (at < text.length() && text.charAt(at) != quote) {
                    literal.append(text.charAt(at++));
                }
                expect(String.valueOf(quote));
                return literal.toString();
            }
            int start = at;
            while (at < text.length() && (Character.isLetterOrDigit(text.charAt(at)) || text.charAt(at) == '.')) {
                at++;
            }
            String word = text.substring(start, at);
            return switch (word) {
                case "true" -> true;
                case "false" -> false;
                case "null" -> null;
                case "" -> throw new SkillFailed(null, "The expression '" + text + "' ends too soon.");
                default -> {
                    try {
                        yield Double.parseDouble(word);
                    } catch (NumberFormatException e) {
                        throw new SkillFailed(null, "The expression '" + text + "' has '" + word + "', which is not"
                                + " a value.");
                    }
                }
            };
        }

        private boolean take(String token) {
            blanks();
            if (text.startsWith(token, at)) {
                // '<' must not take the first half of '<=', and so on: the longer ones are tried first.
                at += token.length();
                return true;
            }
            return false;
        }

        private void expect(String token) {
            if (!take(token)) {
                throw new SkillFailed(null, "The expression '" + text + "' is missing a '" + token + "'.");
            }
        }

        private void blanks() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        private static double number(Object value) {
            if (value instanceof Number number) {
                return number.doubleValue();
            }
            try {
                return Double.parseDouble(String.valueOf(value));
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }

        private static boolean same(Object left, Object right) {
            if (left instanceof Number || right instanceof Number) {
                return left != null && right != null && number(left) == number(right);
            }
            return Objects.equals(left, right);
        }

        private static int compare(Object left, Object right) {
            if (left instanceof String a && right instanceof String b) {
                return a.compareTo(b);
            }
            return Double.compare(number(left), number(right));
        }
    }
}
