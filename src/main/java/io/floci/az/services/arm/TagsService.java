package io.floci.az.services.arm;

import io.floci.az.core.ArmRouter;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.Resettable;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmTypeRegistry;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.directory.ResourceGroup;
import io.floci.az.core.directory.ResourceGroups;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code Microsoft.Resources} tags API: the tags of one scope ({@code Tags_*AtScope} on
 * {@code {scope}/providers/Microsoft.Resources/tags/default}) and a subscription's tag names and values
 * ({@code Tags_List}, {@code Tags_CreateOrUpdate(Value)}, {@code Tags_Delete(Value)} on {@code tagNames}).
 *
 * <p>The tags of a scope are the scope's own: a resource group's are the group's, a resource's are read and written
 * through the resource's handler (an internal {@code GET}, {@code PATCH {"tags": ...}} and {@code GET} read back),
 * so the tags API and the resource never disagree. A subscription's are kept here and echoed on the subscription.
 * Every write answers 200 synchronously, which the spec allows and every recorded Azure answer shows.
 */
@ApplicationScoped
public class TagsService implements Resettable {

    private static final Logger LOG = Logger.getLogger(TagsService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    static final String TYPE = "Microsoft.Resources/tags";
    private static final String SUFFIX = "/providers/microsoft.resources/tags/default";

    /** A path whose last provider segment is {@code Microsoft.Resources/tags/default}, in any casing. */
    private static final Pattern TAGS_AT_SCOPE =
        Pattern.compile("(?i)/?(.+)/providers/Microsoft\\.Resources/tags/default/?(?:[?].*)?");
    private static final Pattern TAG_NAMES =
        Pattern.compile("(?i)subscriptions/([^/?]+)/tagNames(?:/([^/?]+)(?:/tagValues/([^/?]*))?)?/?(?:[?].*)?");
    private static final Pattern SUBSCRIPTION_SCOPE = Pattern.compile("(?i)subscriptions/([^/]+)");
    private static final Pattern GROUP_SCOPE = Pattern.compile("(?i)subscriptions/([^/]+)/resourceGroups/([^/]+)");

    private final ResourceGroups groups;
    private final AzureDirectory directory;
    private final ArmTypeRegistry types;
    private final Instance<ArmRouter> router;

    /** Subscription tags, keyed by the lowercased subscription id. */
    private final Map<String, Map<String, String>> subscriptionTags = new ConcurrentHashMap<>();

    /** Predefined tag names and their predefined values, keyed by the lowercased subscription id. */
    private final Map<String, PredefinedTags> predefined = new ConcurrentHashMap<>();

    /**
     * Locks that make a tags write one read, change and write: two merges at one scope at once must not both start
     * from the same tags and lose one another's change. A scope takes the stripe its lowercased path hashes to.
     */
    private final Object[] writeLocks = newLocks(64);

    @Inject
    public TagsService(ResourceGroups groups, AzureDirectory directory, ArmTypeRegistry types,
                       Instance<ArmRouter> router) {
        this.groups = groups;
        this.directory = directory;
        this.types = types;
        this.router = router;
    }

    /** True for {@code {scope}/providers/Microsoft.Resources/tags/default}: the provider route's guard. */
    public static boolean isTagsAtScopePath(String path) {
        String bare = stripQuery(path);
        int last = ArmPaths.lastIndexOfIgnoreCase(bare, "/providers/");
        return last >= 0 && bare.toLowerCase(Locale.ROOT).endsWith(SUFFIX)
            && last == bare.length() - SUFFIX.length() && TAGS_AT_SCOPE.matcher(path).matches();
    }

    /** True for {@code subscriptions/{s}/tagNames}, a tag name, or a tag value. */
    public static boolean isTagNamesPath(String path) {
        return TAG_NAMES.matcher(path).matches();
    }

    /** The tags of a subscription, or an empty map; echoed on the subscription's body. */
    public Map<String, String> subscriptionTags(String subscriptionId) {
        return subscriptionTags.getOrDefault(subscriptionId.toLowerCase(Locale.ROOT), Map.of());
    }

    @Override
    public void clear() {
        subscriptionTags.clear();
        predefined.clear();
    }

    // ── Tags at a scope ──────────────────────────────────────────────────────

    public Response handleAtScope(AzureRequest req, String method) {
        Matcher matcher = TAGS_AT_SCOPE.matcher(req.resourcePath());
        if (!matcher.matches()) {
            return ArmErrors.notFound("Resource not found: " + req.resourcePath());
        }
        String scope = "/" + matcher.group(1);
        Scope target = scope(scope, req);
        return switch (method) {
            case "GET" -> target.read().map(tags -> answer(scope, tags)).orElseGet(target::missing);
            case "PUT" -> {
                // Strict, as for every write here: a malformed body is 400 InvalidRequestContent, never a replacement
                // by no tags at all.
                Map<String, String> given = tagsOf(ArmJson.parseBodyStrict(req));
                yield write(target, scope, current -> given);
            }
            case "PATCH" -> patch(req, target, scope);
            case "DELETE" -> {
                Response written = write(target, scope, current -> Map.of());
                yield written.getStatus() == 200 ? Response.ok().build() : written;
            }
            default -> Response.status(405).build();
        };
    }

    private Response patch(AzureRequest req, Scope target, String scope) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Map<String, String> given = tagsOf(body);
        String operation = body.get("operation") instanceof String text ? text.toLowerCase(Locale.ROOT) : "";
        return switch (operation) {
            case "replace" -> write(target, scope, current -> given);
            case "merge" -> write(target, scope, current -> merge(current, given));
            case "delete" -> write(target, scope, current -> delete(current, given));
            default -> ArmErrors.error(400, "InvalidRequestContent",
                "The request content was invalid and could not be deserialized: 'operation' must be one of "
                    + "Replace, Merge or Delete.");
        };
    }

    private Response write(Scope target, String scope, TagChange change) {
        synchronized (writeLocks[Math.floorMod(scope.toLowerCase(Locale.ROOT).hashCode(), writeLocks.length)]) {
            Optional<Map<String, String>> current = target.read();
            if (current.isEmpty()) {
                return target.missing();
            }
            Map<String, String> next = change.apply(current.get());
            return target.write(next)
                .orElseGet(() -> target.read().map(tags -> answer(scope, tags)).orElseGet(target::missing));
        }
    }

    private static Object[] newLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    static Map<String, String> merge(Map<String, String> current, Map<String, String> given) {
        Map<String, String> merged = new LinkedHashMap<>(current);
        given.forEach((name, value) -> {
            merged.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
            merged.put(name, value);
        });
        return merged;
    }

    /** Deletes each named tag; a name given with a value deletes the tag only when its value matches. */
    static Map<String, String> delete(Map<String, String> current, Map<String, String> given) {
        Map<String, String> kept = new LinkedHashMap<>(current);
        given.forEach((name, value) -> kept.entrySet().removeIf(existing ->
            existing.getKey().equalsIgnoreCase(name)
                && (value == null || value.isEmpty() || value.equals(existing.getValue()))));
        return kept;
    }

    private static Map<String, Object> tagsResource(String scope, Map<String, String> tags) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", scope + "/providers/Microsoft.Resources/tags/default");
        body.put("name", "default");
        body.put("type", TYPE);
        body.put("properties", Map.of("tags", tags));
        return body;
    }

    private static Response answer(String scope, Map<String, String> tags) {
        return Response.ok(tagsResource(scope, tags)).build();
    }

    /** {@code properties.tags} of a TagsResource or TagsPatchResource; values as strings. */
    private static Map<String, String> tagsOf(Map<String, Object> body) {
        Object properties = body.get("properties");
        return properties instanceof Map<?, ?> map ? strings(map.get("tags")) : Map.of();
    }

    private static Map<String, String> strings(Object raw) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((name, value) -> tags.put(String.valueOf(name), value == null ? "" : String.valueOf(value)));
        }
        return tags;
    }

    // ── Scopes ───────────────────────────────────────────────────────────────

    /** Where a scope's tags live, and how they are read and written. */
    private interface Scope {
        /** The scope's tags, or empty when the scope does not exist. */
        Optional<Map<String, String>> read();

        /** Writes the tags; the failure to answer, or empty on success. */
        Optional<Response> write(Map<String, String> tags);

        /** The answer for a scope that does not exist. */
        Response missing();
    }

    @FunctionalInterface
    private interface TagChange {
        Map<String, String> apply(Map<String, String> current);
    }

    private Scope scope(String scope, AzureRequest req) {
        String bare = scope.substring(1);
        Matcher subscription = SUBSCRIPTION_SCOPE.matcher(bare);
        if (subscription.matches()) {
            return new SubscriptionScope(subscription.group(1));
        }
        Matcher group = GROUP_SCOPE.matcher(bare);
        if (group.matches()) {
            return new GroupScope(group.group(1), group.group(2));
        }
        return new ResourceScope(scope, req);
    }

    private final class SubscriptionScope implements Scope {
        private final String subscriptionId;

        SubscriptionScope(String subscriptionId) {
            this.subscriptionId = subscriptionId;
        }

        @Override
        public Optional<Map<String, String>> read() {
            return directory.subscription(subscriptionId).map(found -> subscriptionTags(subscriptionId));
        }

        @Override
        public Optional<Response> write(Map<String, String> tags) {
            String key = subscriptionId.toLowerCase(Locale.ROOT);
            if (tags.isEmpty()) {
                subscriptionTags.remove(key);
            } else {
                subscriptionTags.put(key, Collections.unmodifiableMap(new LinkedHashMap<>(tags)));
            }
            return Optional.empty();
        }

        @Override
        public Response missing() {
            return ArmErrors.subscriptionNotFound(subscriptionId);
        }
    }

    private final class GroupScope implements Scope {
        private final String subscriptionId;
        private final String name;

        GroupScope(String subscriptionId, String name) {
            this.subscriptionId = subscriptionId;
            this.name = name;
        }

        @Override
        public Optional<Map<String, String>> read() {
            return groups.get(subscriptionId, name).map(group -> strings(group.tags()));
        }

        @Override
        public Optional<Response> write(Map<String, String> tags) {
            Map<String, Object> stored = new LinkedHashMap<>(tags);
            return groups.update(subscriptionId, name, group -> new ResourceGroup(group.subscriptionId(),
                    group.name(), group.location(), stored, group.managedBy(), group.provisioningState()))
                .isPresent() ? Optional.empty() : Optional.of(missing());
        }

        @Override
        public Response missing() {
            return ArmErrors.resourceGroupNotFound(name);
        }
    }

    /** A resource: read and written through its own handler, at the newest api-version floci-az serves for it. */
    private final class ResourceScope implements Scope {
        private final String id;
        private final AzureRequest origin;
        private Response failure;

        ResourceScope(String id, AzureRequest origin) {
            this.id = id;
            this.origin = origin;
        }

        @Override
        public Optional<Map<String, String>> read() {
            Optional<String> version = apiVersion();
            if (version.isEmpty()) {
                failure = ArmErrors.notFound("Resource not found: " + id);
                return Optional.empty();
            }
            Response response = router.get().dispatchInternal("GET", id, Map.of("api-version", version.get()), origin);
            if (response.getStatus() != 200) {
                failure = response;
                return Optional.empty();
            }
            return Optional.of(strings(entity(response).get("tags")));
        }

        @Override
        public Optional<Response> write(Map<String, String> tags) {
            byte[] body;
            try {
                body = MAPPER.writeValueAsString(Map.of("tags", tags)).getBytes(StandardCharsets.UTF_8);
            } catch (JacksonException e) {
                return Optional.of(ArmErrors.error(500, "InternalServerError", e.getMessage()));
            }
            Response response = router.get().dispatchInternal("PATCH", id,
                Map.of("api-version", apiVersion().orElseThrow()), Map.of(), body, origin);
            if (response.getStatus() >= 300) {
                LOG.debugv("Tags at {0}: the resource answered {1} to a tags PATCH", id, response.getStatus());
                return Optional.of(response);
            }
            return Optional.empty();
        }

        @Override
        public Response missing() {
            return failure != null ? failure : ArmErrors.notFound("Resource not found: " + id);
        }

        private Optional<String> apiVersion() {
            return ArmResourceId.parse(id)
                .map(types::match)
                .map(types::apiVersions)
                .filter(versions -> !versions.isEmpty())
                .map(List::getFirst);
        }
    }

    private static Map<String, Object> entity(Response response) {
        Object entity = response.getEntity();
        try {
            if (entity instanceof Map<?, ?>) {
                return ArmJson.cast(entity);
            }
            if (entity instanceof String text && !text.isBlank()) {
                return ArmJson.cast(MAPPER.readValue(text, Map.class));
            }
            if (entity instanceof byte[] raw && raw.length > 0) {
                return ArmJson.cast(MAPPER.readValue(raw, Map.class));
            }
            if (entity != null && !(entity instanceof String) && !(entity instanceof byte[])) {
                return ArmJson.cast(MAPPER.convertValue(entity, Map.class));
            }
        } catch (JacksonException | IllegalArgumentException e) {
            LOG.debugv("Tags: a resource answered a body that is not a JSON object ({0})", e.getMessage());
        }
        return Map.of();
    }

    // ── Subscription tag names and values ────────────────────────────────────

    /**
     * {@code Tags_List} and the predefined tag operations.
     *
     * @param inUse the subscription's resources (the generic resource index), whose tags count as in use
     */
    public Response handleTagNames(AzureRequest req, String method, Supplier<List<Map<String, Object>>> inUse) {
        Matcher matcher = TAG_NAMES.matcher(req.resourcePath());
        if (!matcher.matches()) {
            return ArmErrors.notFound("Resource not found: " + req.resourcePath());
        }
        String subscriptionId = matcher.group(1);
        String name = matcher.group(2);
        String value = matcher.group(3);
        if (directory.subscription(subscriptionId).isEmpty()) {
            return ArmErrors.subscriptionNotFound(subscriptionId);
        }
        PredefinedTags names = predefined.computeIfAbsent(subscriptionId.toLowerCase(Locale.ROOT),
            key -> new PredefinedTags());
        if (name == null) {
            return "GET".equals(method)
                ? Response.ok(Map.of("value", summary(subscriptionId, names, inUse.get()))).build()
                : Response.status(405).build();
        }
        if (value == null) {
            return switch (method) {
                case "PUT" -> {
                    Usage usage = usage(subscriptionId, inUse.get());
                    boolean created = names.addName(name) && usage.count(name) == 0;
                    yield Response.status(created ? 201 : 200)
                        .entity(tagDetails(subscriptionId, names.spelling(name), usage, names))
                        .build();
                }
                case "DELETE" -> Response.status(names.removeName(name) ? 200 : 204).build();
                default -> Response.status(405).build();
            };
        }
        return switch (method) {
            case "PUT" -> {
                boolean created = names.addValue(name, value);
                Usage usage = usage(subscriptionId, inUse.get());
                yield Response.status(created ? 201 : 200)
                    .entity(tagValue(subscriptionId, names.spelling(name), value, usage.count(name, value)))
                    .build();
            }
            case "DELETE" -> Response.status(names.removeValue(name, value) ? 200 : 204).build();
            default -> Response.status(405).build();
        };
    }

    /** Every tag name in use or predefined, with its values and usage counts, predefined names first. */
    private List<Map<String, Object>> summary(String subscriptionId, PredefinedTags names,
                                              List<Map<String, Object>> resources) {
        Usage usage = usage(subscriptionId, resources);
        Map<String, String> spellings = new LinkedHashMap<>();
        names.names().forEach(name -> spellings.putIfAbsent(name.toLowerCase(Locale.ROOT), name));
        usage.names().forEach(name -> spellings.putIfAbsent(name.toLowerCase(Locale.ROOT), name));
        List<Map<String, Object>> value = new ArrayList<>();
        spellings.values().forEach(name -> value.add(tagDetails(subscriptionId, name, usage, names)));
        return value;
    }

    private static Map<String, Object> tagDetails(String subscriptionId, String name, Usage usage,
                                                  PredefinedTags names) {
        Map<String, String> values = new LinkedHashMap<>();
        names.values(name).forEach(value -> values.putIfAbsent(value, value));
        usage.values(name).forEach(value -> values.putIfAbsent(value, value));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("id", tagNameId(subscriptionId, name));
        details.put("tagName", name);
        details.put("count", count(usage.count(name)));
        details.put("values", values.keySet().stream()
            .map(value -> tagValue(subscriptionId, name, value, usage.count(name, value)))
            .toList());
        return details;
    }

    private static Map<String, Object> tagValue(String subscriptionId, String name, String value, int count) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", tagNameId(subscriptionId, name) + "/tagValues/" + value);
        body.put("tagValue", value);
        body.put("count", count(count));
        return body;
    }

    private static String tagNameId(String subscriptionId, String name) {
        return "/subscriptions/" + subscriptionId + "/tagNames/" + name;
    }

    private static Map<String, Object> count(int value) {
        Map<String, Object> count = new LinkedHashMap<>();
        count.put("type", "Total");
        count.put("value", value);
        return count;
    }

    /** The tags in use in a subscription: on its resources, its resource groups and itself. */
    private Usage usage(String subscriptionId, List<Map<String, Object>> resources) {
        Usage usage = new Usage();
        resources.forEach(resource -> usage.add(strings(resource.get("tags"))));
        groups.list(subscriptionId).forEach(group -> usage.add(strings(group.tags())));
        usage.add(subscriptionTags(subscriptionId));
        return usage;
    }

    /**
     * Tag usage counts; names compare case-insensitively, values exactly. A count is of tagged objects: one whose
     * tags spell a name twice ({@code Env} and {@code env}) uses that name, and each of its values, once.
     */
    private static final class Usage {
        private final Map<String, String> spellings = new LinkedHashMap<>();
        private final Map<String, Integer> nameCounts = new LinkedHashMap<>();
        private final Map<String, Map<String, Integer>> valueCounts = new LinkedHashMap<>();

        void add(Map<String, String> tags) {
            Map<String, Set<String>> seen = new HashMap<>();
            tags.forEach((name, value) -> {
                String key = name.toLowerCase(Locale.ROOT);
                spellings.putIfAbsent(key, name);
                Set<String> values = seen.get(key);
                if (values == null) {
                    values = new HashSet<>();
                    seen.put(key, values);
                    nameCounts.merge(key, 1, Integer::sum);
                }
                if (values.add(value)) {
                    valueCounts.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).merge(value, 1, Integer::sum);
                }
            });
        }

        List<String> names() {
            return List.copyOf(spellings.values());
        }

        List<String> values(String name) {
            return List.copyOf(valueCounts.getOrDefault(name.toLowerCase(Locale.ROOT), Map.of()).keySet());
        }

        int count(String name) {
            return nameCounts.getOrDefault(name.toLowerCase(Locale.ROOT), 0);
        }

        int count(String name, String value) {
            return valueCounts.getOrDefault(name.toLowerCase(Locale.ROOT), Map.of()).getOrDefault(value, 0);
        }
    }

    /** One subscription's predefined tag names, case-insensitive, each with its predefined values. */
    private static final class PredefinedTags {
        private final Map<String, String> spellings = new LinkedHashMap<>();
        private final Map<String, List<String>> values = new LinkedHashMap<>();

        synchronized boolean addName(String name) {
            String key = name.toLowerCase(Locale.ROOT);
            if (spellings.containsKey(key)) {
                return false;
            }
            spellings.put(key, name);
            values.put(key, new ArrayList<>());
            return true;
        }

        synchronized boolean removeName(String name) {
            String key = name.toLowerCase(Locale.ROOT);
            values.remove(key);
            return spellings.remove(key) != null;
        }

        synchronized boolean addValue(String name, String value) {
            addName(name);
            List<String> known = values.get(name.toLowerCase(Locale.ROOT));
            if (known.contains(value)) {
                return false;
            }
            known.add(value);
            return true;
        }

        synchronized boolean removeValue(String name, String value) {
            List<String> known = values.get(name.toLowerCase(Locale.ROOT));
            return known != null && known.remove(value);
        }

        synchronized String spelling(String name) {
            return spellings.getOrDefault(name.toLowerCase(Locale.ROOT), name);
        }

        synchronized List<String> names() {
            return List.copyOf(spellings.values());
        }

        synchronized List<String> values(String name) {
            return List.copyOf(values.getOrDefault(name.toLowerCase(Locale.ROOT), List.of()));
        }
    }

    private static String stripQuery(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }
}
