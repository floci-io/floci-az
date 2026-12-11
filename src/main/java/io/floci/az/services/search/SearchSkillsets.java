package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.search.SearchDataPlane.ApiVersion;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchResourceCrud.Entry;
import io.floci.az.services.search.SearchResourceCrud.Scope;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.az.services.search.SearchDataSources.map;
import static io.floci.az.services.search.SearchDataSources.object;
import static io.floci.az.services.search.SearchDataSources.refuse;
import static io.floci.az.services.search.SearchDataSources.string;

/**
 * The skillsets of the search services: the {@code /skillsets} operations of the data-plane spec, and the preview's
 * {@code search.resetskills}. Every skill type is stored and answered with each property its type declares, unset
 * ones as {@code null}, as the SDK test recordings show. A skill type the request's api-version does not have is
 * refused, in the recorded words. Which skills an indexer runs is {@link SearchSkills}'s business.
 */
@ApplicationScoped
public class SearchSkillsets {

    private static final String ODATA_TYPE = "@odata.type";
    private static final String PREFIX = "#Microsoft.Skills.";

    /**
     * When a skill type came and went, from the data-plane specs: the first stable and preview api-versions that have
     * it (null for none), and the last ones, for the two that were retired (null while it is current).
     */
    private record Availability(String stableFrom, String previewFrom, String stableUntil, String previewUntil) {

        static Availability since(String stableFrom, String previewFrom) {
            return new Availability(stableFrom, previewFrom, null, null);
        }
    }

    private static final Availability ALWAYS = Availability.since("2020-06-30", "2020-06-30");

    /** The skill types and the properties of their own each declares in api-version {@code 2026-04-01}. */
    private static final Map<String, List<String>> PROPERTIES = Map.ofEntries(
            Map.entry("Custom.ChatCompletionSkill", List.of("uri", "authIdentity", "apiKey", "commonModelParameters",
                    "extraParameters", "extraParametersBehavior", "responseFormat")),
            Map.entry("Custom.WebApiSkill", List.of("uri", "httpHeaders", "httpMethod", "timeout", "batchSize",
                    "degreeOfParallelism", "authResourceId", "authIdentity")),
            Map.entry("Custom.AmlSkill", List.of("uri", "key", "resourceId", "timeout", "region",
                    "degreeOfParallelism")),
            Map.entry("Text.AzureOpenAIEmbeddingSkill", List.of("resourceUri", "deploymentId", "apiKey",
                    "authIdentity", "modelName", "dimensions")),
            Map.entry("Text.CustomEntityLookupSkill", List.of("defaultLanguageCode", "entitiesDefinitionUri",
                    "inlineEntitiesDefinition", "globalDefaultCaseSensitive", "globalDefaultAccentSensitive",
                    "globalDefaultFuzzyEditDistance")),
            Map.entry("Text.EntityRecognitionSkill", List.of("categories", "defaultLanguageCode",
                    "includeTypelessEntities", "minimumPrecision")),
            Map.entry("Text.KeyPhraseExtractionSkill", List.of("defaultLanguageCode", "maxKeyPhraseCount",
                    "modelVersion")),
            Map.entry("Text.LanguageDetectionSkill", List.of("defaultCountryHint", "modelVersion")),
            Map.entry("Text.MergeSkill", List.of("insertPreTag", "insertPostTag")),
            Map.entry("Text.PIIDetectionSkill", List.of("defaultLanguageCode", "minimumPrecision", "maskingMode",
                    "maskingCharacter", "modelVersion", "piiCategories", "domain")),
            Map.entry("Text.SentimentSkill", List.of("defaultLanguageCode")),
            Map.entry("Text.SplitSkill", List.of("defaultLanguageCode", "textSplitMode", "maximumPageLength",
                    "pageOverlapLength", "maximumPagesToTake")),
            Map.entry("Text.TranslationSkill", List.of("defaultToLanguageCode", "defaultFromLanguageCode",
                    "suggestedFrom")),
            Map.entry("Text.V3.EntityLinkingSkill", List.of("defaultLanguageCode", "minimumPrecision",
                    "modelVersion")),
            Map.entry("Text.V3.EntityRecognitionSkill", List.of("categories", "defaultLanguageCode",
                    "minimumPrecision", "modelVersion")),
            Map.entry("Text.V3.SentimentSkill", List.of("defaultLanguageCode", "includeOpinionMining",
                    "modelVersion")),
            Map.entry("Util.ConditionalSkill", List.of()),
            Map.entry("Util.ContentUnderstandingSkill", List.of("extractionOptions", "chunkingProperties")),
            Map.entry("Util.DocumentExtractionSkill", List.of("parsingMode", "dataToExtract", "configuration")),
            Map.entry("Util.DocumentIntelligenceLayoutSkill", List.of("outputFormat", "outputMode",
                    "markdownHeaderDepth", "extractionOptions", "chunkingProperties")),
            Map.entry("Util.ShaperSkill", List.of()),
            Map.entry("Vision.ImageAnalysisSkill", List.of("defaultLanguageCode", "visualFeatures", "details")),
            Map.entry("Vision.OcrSkill", List.of("defaultLanguageCode", "detectOrientation", "lineEnding")),
            Map.entry("Vision.VectorizeSkill", List.of("modelVersion")));

    /** The skill types that are not in every api-version since {@code 2020-06-30}. */
    private static final Map<String, Availability> AVAILABILITY = Map.of(
            "Custom.ChatCompletionSkill", Availability.since("2026-04-01", "2025-11-01"),
            "Custom.AmlSkill", Availability.since(null, "2021-04-30"),
            "Text.AzureOpenAIEmbeddingSkill", Availability.since("2024-07-01", "2023-10-01"),
            "Text.EntityRecognitionSkill", new Availability("2020-06-30", "2020-06-30", "2025-09-01", "2025-08-01"),
            "Text.SentimentSkill", new Availability("2020-06-30", "2020-06-30", "2025-09-01", "2025-08-01"),
            "Util.ContentUnderstandingSkill", Availability.since("2026-04-01", "2025-11-01"),
            "Util.DocumentIntelligenceLayoutSkill", Availability.since("2025-09-01", "2024-11-01"),
            "Vision.VectorizeSkill", Availability.since(null, "2024-05-01"));

    private final SearchResourceCrud crud;

    @Inject
    public SearchSkillsets(StorageFactory storageFactory) {
        this.crud = new SearchResourceCrud(storageFactory.create(SearchIndexes.STORE), new SearchResourceCrud.Kind(
                "sks", "skillsets", "skillset", SearchSkillsets::normalise, (stored, apiVersion) -> stored,
                "No skillset with the name '%1$s' was found in service '%2$s'.",
                "No skillset with the name '%1$s' was found in a service named '%2$s'.",
                (scope, written, name) -> { }));
    }

    /**
     * Serves a request under {@code /skillsets}. {@code search.resetskills} answers {@code 204}: floci-az keeps no
     * enrichment cache, so an indexer's next run runs every skill anyway.
     */
    public Response handle(AzureRequest req, String cloud, String service, Optional<String> name, List<String> rest,
                           String serviceUrl) {
        Scope scope = new Scope(cloud, service, req.queryParams().get("api-version"));
        if (!rest.isEmpty()) {
            if (name.isPresent() && rest.size() == 1 && "search.resetskills".equalsIgnoreCase(rest.getFirst())) {
                if (!"POST".equalsIgnoreCase(req.method())) {
                    return SearchErrors.methodNotAllowed();
                }
                // A preview operation: the stable api-versions do not have it.
                if (!ApiVersion.since(scope.apiVersion(), null, SearchIndexers.RESET_PREVIEW)) {
                    return SearchErrors.notFound("This skillset operation is not served in api-version '"
                            + scope.apiVersion() + "': search.resetskills");
                }
                return crud.find(cloud, service, name.get()).isPresent() ? Response.noContent().build()
                        : crud.notFound(scope, name.get());
            }
            return SearchErrors.notFound("This skillset operation is not served: " + String.join("/", rest));
        }
        return crud.handle(req, scope, name, serviceUrl);
    }

    /** The skillset {@code name} of a service as stored, or empty. */
    Optional<Map<String, Object>> find(String cloud, String service, String name) {
        return crud.find(cloud, service, name).map(Entry::resource);
    }

    int count(String cloud, String service) {
        return crud.count(cloud, service);
    }

    void deleteAll(String cloud, String service) {
        crud.deleteAll(cloud, service);
    }

    void clear() {
        crud.clear();
    }

    // ── Checking ─────────────────────────────────────────────────────────────

    private static Map<String, Object> normalise(Scope scope, Map<String, Object> sent,
                                                 Optional<Map<String, Object>> existing) {
        if (!(sent.get("skills") instanceof List<?> skills)) {
            throw sent.get("skills") == null ? refuse("The skillset needs 'skills'.")
                    : new Refused(SearchErrors.invalid("'skills' must be an array."));
        }
        List<Map<String, Object>> normalised = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < skills.size(); i++) {
            Map<String, Object> skill = skill(skills.get(i), i, scope.apiVersion());
            if (!names.add((String) skill.get("name"))) {
                throw refuse("The skillset has more than one skill named '" + skill.get("name") + "'.");
            }
            normalised.add(skill);
        }
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("name", sent.get("name"));
        resource.put("description", string(sent, "description"));
        resource.put("skills", normalised);
        resource.put("cognitiveServices", object(sent, "cognitiveServices"));
        resource.put("knowledgeStore", object(sent, "knowledgeStore"));
        resource.put("indexProjections", projections(object(sent, "indexProjections")));
        resource.put("encryptionKey", object(sent, "encryptionKey"));
        return resource;
    }

    /**
     * A skill as stored: {@code @odata.type}, {@code name} ({@code #1} and on for an unnamed one, as Learn
     * describes), {@code description}, {@code context} ({@code /document} by default), the type's own properties,
     * then {@code inputs} and {@code outputs}.
     */
    /** Learn's default page length of a split skill, in characters. */
    private static final int SPLIT_PAGE_LENGTH = 5000;

    private static Map<String, Object> skill(Object sent, int position, String apiVersion) {
        if (!(sent instanceof Map<?, ?>)) {
            throw new Refused(SearchErrors.invalid("Each skill must be an object."));
        }
        Map<String, Object> skill = map(sent);
        if (!(skill.get(ODATA_TYPE) instanceof String type)) {
            throw refuse("Each skill needs an '@odata.type'.");
        }
        String shortType = type.startsWith(PREFIX) ? type.substring(PREFIX.length()) : null;
        List<String> own = shortType == null ? null : PROPERTIES.get(shortType);
        if (own == null) {
            throw new Refused(SearchErrors.invalid("The skill type '" + type + "' is not known."));
        }
        checkAvailable(shortType, apiVersion);
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(ODATA_TYPE, type);
        Object name = skill.get("name");
        stored.put("name", name instanceof String text && !text.isBlank() ? text : "#" + (position + 1));
        stored.put("description", string(skill, "description"));
        stored.put("context", skill.get("context") instanceof String context ? context : "/document");
        for (String property : own) {
            stored.put(property, skill.get(property));
        }
        // What the type does not declare in 2026-04-01 (a preview's properties) is kept as it was sent.
        skill.forEach((property, value) -> {
            if (!stored.containsKey(property) && !"inputs".equals(property) && !"outputs".equals(property)) {
                stored.put(property, value);
            }
        });
        stored.put("inputs", inputs(skill.get("inputs")));
        stored.put("outputs", outputs(skill.get("outputs")));
        if ("Text.SplitSkill".equals(shortType)) {
            checkSplit(stored);
        }
        if ("Text.AzureOpenAIEmbeddingSkill".equals(shortType)) {
            checkEmbedding(stored);
        }
        return stored;
    }

    /**
     * An embedding skill's {@code dimensions}, as Learn gives them: from 1 to the model's own size (1536, or 3072
     * for text-embedding-3-large), as the embedding is made that long.
     */
    private static void checkEmbedding(Map<String, Object> skill) {
        if (skill.get("dimensions") == null) {
            return;
        }
        int most = SearchSkills.modelDimensions(skill.get("modelName"));
        int dimensions = whole(skill, "dimensions");
        if (dimensions < 1 || dimensions > most) {
            throw refuse("The embedding skill's 'dimensions' must be between 1 and " + most + " for its model.");
        }
    }

    /**
     * A split skill's lengths, as Learn gives them: a page of characters is 300 to 50000 long (5000 unless set), a
     * page of tokens at least 1, the overlap less than half a page, and the pages to take not negative.
     */
    private static void checkSplit(Map<String, Object> skill) {
        boolean tokens = "azureOpenAITokens".equals(skill.get("unit"));
        int page = SPLIT_PAGE_LENGTH;
        if (skill.get("maximumPageLength") != null) {
            page = whole(skill, "maximumPageLength");
            if (tokens ? page < 1 : page < 300 || page > 50000) {
                throw refuse("The split skill's 'maximumPageLength' must be " + (tokens ? "at least 1"
                        : "between 300 and 50000") + ".");
            }
        }
        if (skill.get("pageOverlapLength") != null) {
            int overlap = whole(skill, "pageOverlapLength");
            if (overlap < 0 || overlap * 2 >= page) {
                throw refuse("The split skill's 'pageOverlapLength' must be at least 0 and less than half the"
                        + " 'maximumPageLength'.");
            }
        }
        if (skill.get("maximumPagesToTake") != null && whole(skill, "maximumPagesToTake") < 0) {
            throw refuse("The split skill's 'maximumPagesToTake' must be at least 0.");
        }
    }

    private static int whole(Map<String, Object> skill, String property) {
        Object value = skill.get(property);
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                // Refused below.
            }
        }
        throw new Refused(SearchErrors.cannotConvert(value, "Edm.Int32"));
    }

    private static void checkAvailable(String shortType, String apiVersion) {
        Availability availability = AVAILABILITY.getOrDefault(shortType, ALWAYS);
        if (!SearchDataPlane.ApiVersion.since(apiVersion, availability.stableFrom(), availability.previewFrom())) {
            String first = availability.previewFrom() == null ? availability.stableFrom()
                    : availability.previewFrom() + "-Preview";
            throw new Refused(SearchErrors.invalid("The requested API version does not support the resource"
                    + " Microsoft.Skills." + shortType + ". Make sure to use API version beginning with " + first));
        }
        boolean preview = SearchDataPlane.ApiVersion.parse(apiVersion).preview();
        String until = preview ? availability.previewUntil() : availability.stableUntil();
        if (until != null && SearchDataPlane.ApiVersion.parse(apiVersion).date().compareTo(until) > 0) {
            throw new Refused(SearchErrors.invalid("The requested API version does not support the resource"
                    + " Microsoft.Skills." + shortType + ", which was retired; its V3 skill replaces it."));
        }
    }

    /** Inputs as stored: {@code name}, {@code source}, {@code sourceContext} and nested {@code inputs}. */
    private static List<Map<String, Object>> inputs(Object sent) {
        if (!(sent instanceof List<?> list)) {
            throw refuse("Each skill needs 'inputs'.");
        }
        List<Map<String, Object>> inputs = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> input = map(item);
            if (!(input.get("name") instanceof String name)) {
                throw refuse("Each skill input needs a 'name'.");
            }
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("name", name);
            stored.put("source", string(input, "source"));
            stored.put("sourceContext", string(input, "sourceContext"));
            stored.put("inputs", input.get("inputs") == null ? List.of() : inputs(input.get("inputs")));
            inputs.add(stored);
        }
        return inputs;
    }

    /** Outputs as stored: {@code name} and {@code targetName}, which is the name when none is sent. */
    private static List<Map<String, Object>> outputs(Object sent) {
        if (!(sent instanceof List<?> list)) {
            throw refuse("Each skill needs 'outputs'.");
        }
        List<Map<String, Object>> outputs = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> output = map(item);
            if (!(output.get("name") instanceof String name)) {
                throw refuse("Each skill output needs a 'name'.");
            }
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("name", name);
            stored.put("targetName", output.get("targetName") instanceof String target ? target : name);
            outputs.add(stored);
        }
        return outputs;
    }

    /**
     * A projection's mappings: each an object with a {@code name}, and a {@code source} or nested {@code inputs}
     * checked the same way, so no mapping is saved that would leave its field out without a word.
     */
    private static void checkMappings(List<?> mappings, String target) {
        for (Object item : mappings) {
            if (!(item instanceof Map<?, ?> mapping) || !(mapping.get("name") instanceof String name)
                    || name.isBlank()) {
                throw refuse("Each mapping of the index projection selector for '" + target + "' needs a 'name'.");
            }
            if (mapping.get("inputs") instanceof List<?> inputs && !inputs.isEmpty()) {
                checkMappings(inputs, target);
            } else if (!(mapping.get("source") instanceof String source) || source.isBlank()) {
                throw refuse("The mapping '" + name + "' of the index projection selector for '" + target
                        + "' needs a 'source' or 'inputs'.");
            }
        }
    }

    /** The {@code indexProjections}, each selector checked for what the spec requires. */
    private static Map<String, Object> projections(Map<String, Object> sent) {
        if (sent == null) {
            return null;
        }
        if (!(sent.get("selectors") instanceof List<?> selectors) || selectors.isEmpty()) {
            throw refuse("'indexProjections' needs at least one selector.");
        }
        for (Object item : selectors) {
            Map<String, Object> selector = map(item);
            for (String property : List.of("targetIndexName", "parentKeyFieldName", "sourceContext")) {
                if (!(selector.get(property) instanceof String)) {
                    throw refuse("Each index projection selector needs a '" + property + "'.");
                }
            }
            if (!(selector.get("mappings") instanceof List<?> mappings)) {
                throw refuse("Each index projection selector needs 'mappings'.");
            }
            checkMappings(mappings, (String) selector.get("targetIndexName"));
        }
        Map<String, Object> projections = new LinkedHashMap<>();
        projections.put("selectors", sent.get("selectors"));
        projections.put("parameters", sent.get("parameters"));
        return projections;
    }
}
