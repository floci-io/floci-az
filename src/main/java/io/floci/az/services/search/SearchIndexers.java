package io.floci.az.services.search;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.services.search.SearchDataPlane.ApiVersion;
import io.floci.az.services.search.SearchDataSources.DataSource;
import io.floci.az.services.search.SearchDocuments.IndexerAction;
import io.floci.az.services.search.SearchDocuments.IndexerOutcome;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchIndexerSources.Item;
import io.floci.az.services.search.SearchResourceCrud.Entry;
import io.floci.az.services.search.SearchResourceCrud.Scope;
import io.floci.az.services.search.SearchSkills.Node;
import io.floci.az.services.search.SearchSkills.Projected;
import io.floci.az.services.search.SearchSkills.SkillFailed;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The indexers of the search services: the {@code /indexers} operations of the data-plane spec, with
 * {@code search.run}, {@code search.reset}, {@code search.status} and the preview's {@code search.resetdocs} and
 * {@code search.resync}, and the runs themselves.
 *
 * <p>An indexer runs in the background when it is created or changed, unless it is {@code disabled}, as the SDK test
 * recordings show (a status read right after a create has a finished run), when {@code search.run} asks, and on its
 * {@code schedule}. A run reads its data source ({@link SearchIndexerSources}), maps each item's fields onto the
 * target index (implicitly by name, then by {@code fieldMappings}), runs the skillset ({@link SearchSkills}), applies
 * the {@code outputFieldMappings}, writes the index projections, and merges or uploads the documents in batches of
 * {@code batchSize}. Its result goes to {@code search.status}, newest first, at most 50 of them, as Learn says.
 *
 * <p>The answers, the defaults filled in and the texts of a missing indexer or data source are the recorded ones.
 * Where floci-az differs from Azure:
 * <ul>
 *   <li>A {@code search.run} while the indexer runs answers {@code 202} and runs it again after, rather than
 *       {@code 409}: floci-az's first run starts at once on create, where a client calling {@code search.run} right
 *       after expects no conflict.</li>
 *   <li>{@code search.resetdocs} makes the next run read every item again, not just the named ones;
 *       {@code search.resync} answers {@code 204} and changes nothing.</li>
 *   <li>Projected documents that a newer run no longer makes are not deleted.</li>
 * </ul>
 */
@ApplicationScoped
public class SearchIndexers {

    private static final Logger LOG = Logger.getLogger(SearchIndexers.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final char SEP = '\0';
    private static final String STATUS_PREFIX = "ixs" + SEP;
    private static final int MAX_HISTORY = 50;
    /** The previews that have {@code search.resetdocs} and {@code search.resetskills}, as the spec's versions show. */
    static final String RESET_PREVIEW = "2021-04-30";
    /** {@code search.resync}: the previews from {@code 2025-05-01-preview}, and stable from {@code 2026-10-01} (Learn). */
    private static final String RESYNC_PREVIEW = "2025-05-01";
    private static final String RESYNC_STABLE = "2026-10-01";
    /** The errors and warnings a run keeps for its status; every one is counted. floci-az's own number. */
    static final int MAX_DIAGNOSTICS = 100;
    private static final Duration MIN_INTERVAL = Duration.ofMinutes(5);
    private static final Instant FIRST_START = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LAST_START = Instant.parse("+10000-01-01T00:00:00Z");
    private static final Duration MAX_INTERVAL = Duration.ofDays(1);
    private static final int BLOB_BATCH_SIZE = 10;
    private static final int OTHER_BATCH_SIZE = 1000;
    private static final String SUCCESS = "success";
    private static final String IN_PROGRESS = "inProgress";
    private static final String TRANSIENT_FAILURE = "transientFailure";
    private static final String RESET = "reset";
    private static final Instant NEVER = Instant.parse("0001-01-01T00:00:00Z");

    /**
     * What Learn's indexer limits give a tier: the longest run, the largest blob read, and the most characters taken
     * from one. {@code basic} is as recorded.
     */
    private record Limits(String maxRunTime, long maxDocumentExtractionSize,
                          long maxDocumentContentCharactersToExtract) {
    }

    private static final Map<String, Limits> LIMITS = Map.of(
            "free", new Limits("PT3M", 16_777_216L, 32_000L),
            "basic", new Limits("P1D", 16_777_216L, 524_288L),
            "standard", new Limits("P1D", 134_217_728L, 4_000_000L),
            "standard2", new Limits("P1D", 268_435_456L, 8_000_000L),
            "standard3", new Limits("P1D", 268_435_456L, 16_000_000L),
            "storage_optimized_l1", new Limits("P1D", 268_435_456L, 16_000_000L),
            "storage_optimized_l2", new Limits("P1D", 268_435_456L, 16_000_000L));

    private final StorageBackend<String, StoredObject> storage;
    private final SearchResourceCrud crud;
    private final SearchDataSources dataSources;
    private final SearchSkillsets skillsets;
    private final SearchIndexes indexes;
    private final SearchDocuments documents;
    private final SearchIndexerSources sources;
    private final SearchSkills skills;
    private final EmulatorConfig config;
    /** Fires the schedules: it only starts runs, so a slow run never holds up another indexer's schedule. */
    private final ScheduledThreadPoolExecutor timer = daemonTimer();
    /** Runs the indexers: one thread for each indexer that is running, as each runs one run at a time. */
    private final ExecutorService runner = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "floci-az-search-indexer");
        thread.setDaemon(true);
        return thread;
    });
    /**
     * The run going for each indexer. A run stands while it is the one here: deleting the indexer or resetting the
     * state takes it out, so it stores nothing more, and a new indexer of the same name gets a run of its own.
     * Changed under {@link #statusLock}; an entry leaves with its run, so nothing is kept for indexers gone.
     */
    private final Map<String, Run> running = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> schedules = new ConcurrentHashMap<>();
    /** Guards the changes of {@link #running}, the checks a finishing run makes, and the status records. */
    private final Object statusLock = new Object();

    /** A run loop of an indexer, and whether another run was asked for meanwhile. */
    private static final class Run {
        boolean again;
    }

    @Inject
    public SearchIndexers(StorageFactory storageFactory, SearchDataSources dataSources, SearchSkillsets skillsets,
                          SearchIndexes indexes, SearchDocuments documents, SearchIndexerSources sources,
                          SearchSkills skills, EmulatorConfig config) {
        this.storage = storageFactory.create(SearchIndexes.STORE);
        this.config = config;
        this.dataSources = dataSources;
        this.skillsets = skillsets;
        this.indexes = indexes;
        this.documents = documents;
        this.sources = sources;
        this.skills = skills;
        this.crud = new SearchResourceCrud(storage, new SearchResourceCrud.Kind("ixr", "indexers", "indexer",
                this::normalise, SearchIndexers::answer,
                "Indexer '%1$s' was not found in service '%2$s'.",
                "Indexer '%1$s' was not found in service '%2$s'.",
                this::changed));
    }

    /** Arms the schedules of the stored indexers, as a restarted service carries on with them, if search is on. */
    void onStart(@Observes StartupEvent event) {
        if (!config.services().search().enabled()) {
            return;
        }
        for (SearchResourceCrud.Owned owned : crud.all()) {
            arm(owned.cloud(), owned.service(), owned.entry().resource());
        }
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
        runner.shutdownNow();
    }

    private static ScheduledThreadPoolExecutor daemonTimer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "floci-az-search-indexer-schedule");
            thread.setDaemon(true);
            return thread;
        });
        // A cancelled schedule leaves the queue at once, not when it would have fired.
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    // ── Requests ─────────────────────────────────────────────────────────────

    /**
     * Serves a request under {@code /indexers}.
     *
     * @param sku the service's SKU, for the limits {@code search.status} reports
     */
    public Response handle(AzureRequest req, String cloud, String service, Optional<String> name, List<String> rest,
                           String serviceUrl, Supplier<String> sku) {
        Scope scope = new Scope(cloud, service, req.queryParams().get("api-version"));
        if (rest.isEmpty()) {
            return crud.handle(req, scope, name, serviceUrl);
        }
        if (name.isEmpty() || rest.size() != 1) {
            return SearchErrors.notFound("This indexer operation is not served: " + String.join("/", rest));
        }
        String operation = rest.getFirst().toLowerCase(Locale.ROOT);
        String method = req.method().toUpperCase(Locale.ROOT);
        boolean served = switch (operation) {
            case "search.resetdocs" -> ApiVersion.since(scope.apiVersion(), null, RESET_PREVIEW);
            case "search.resync" -> ApiVersion.since(scope.apiVersion(), RESYNC_STABLE, RESYNC_PREVIEW);
            default -> true;
        };
        if (!served) {
            return SearchErrors.notFound("This indexer operation is not served in api-version '" + scope.apiVersion()
                    + "': " + rest.getFirst());
        }
        Optional<Entry> indexer = crud.find(cloud, service, name.get());
        if (indexer.isEmpty()) {
            return crud.notFound(scope, name.get());
        }
        String indexerName = indexer.get().name();
        return switch (operation) {
            case "search.status" -> "GET".equals(method)
                    ? status(scope, indexerName, serviceUrl, sku.get()) : SearchErrors.methodNotAllowed();
            case "search.run" -> "POST".equals(method) ? run(cloud, service, indexerName)
                    : SearchErrors.methodNotAllowed();
            case "search.reset" -> "POST".equals(method) ? reset(cloud, service, indexerName)
                    : SearchErrors.methodNotAllowed();
            case "search.resetdocs" -> "POST".equals(method) ? resetDocs(cloud, service, indexerName)
                    : SearchErrors.methodNotAllowed();
            case "search.resync" -> "POST".equals(method) ? Response.noContent().build()
                    : SearchErrors.methodNotAllowed();
            default -> SearchErrors.notFound("This indexer operation is not served: " + rest.getFirst());
        };
    }

    /** {@code Indexers_Run}: {@code 202}, the run going in the background. */
    private Response run(String cloud, String service, String name) {
        start(cloud, service, name);
        return Response.accepted().build();
    }

    /**
     * {@code Indexers_Reset}: {@code 204}. The change tracking starts over, and the history gets a {@code reset}
     * entry, as recorded.
     */
    private Response reset(String cloud, String service, String name) {
        Instant now = Instant.now();
        updateStatus(cloud, service, name, status -> {
            status.put("mark", null);
            status.put("resetAt", now.toString());
            status.put("lastFullEnumerationStartTime", null);
            status.put("lastAttemptedEnumerationStartTime", null);
            Map<String, Object> entry = result(RESET, now, null);
            entry.put("endTime", now.toString());
            push(status, entry);
        });
        return Response.noContent().build();
    }

    /** {@code Indexers_ResetDocs}: {@code 204}; the next run reads every item again. */
    private Response resetDocs(String cloud, String service, String name) {
        String now = Instant.now().toString();
        updateStatus(cloud, service, name, status -> {
            status.put("mark", null);
            status.put("resetAt", now);
        });
        return Response.noContent().build();
    }

    /** {@code Indexers_GetStatus}, in the recorded shape. */
    private Response status(Scope scope, String name, String serviceUrl, String sku) {
        Map<String, Object> status = readStatus(scope.cloud(), scope.service(), name);
        List<Map<String, Object>> history = history(status);
        Limits limits = LIMITS.getOrDefault(sku, LIMITS.get("standard"));
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("maxRunTime", limits.maxRunTime());
        limit.put("maxDocumentExtractionSize", limits.maxDocumentExtractionSize());
        limit.put("maxDocumentContentCharactersToExtract", limits.maxDocumentContentCharactersToExtract());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", serviceUrl + "/$metadata#"
                + SearchIndexes.modelType(scope.apiVersion(), "IndexerExecutionInfo"));
        body.put("name", name);
        body.put("status", "running");
        body.put("lastResult", history.isEmpty() ? null : history.getFirst());
        body.put("executionHistory", history);
        body.put("limits", limit);
        return SearchErrors.json(200, body).build();
    }

    // ── Checking and answering ───────────────────────────────────────────────

    private Map<String, Object> normalise(Scope scope, Map<String, Object> sent,
                                          Optional<Map<String, Object>> existing) {
        String dataSource = required(sent, "dataSourceName");
        String targetIndex = required(sent, "targetIndexName");
        String skillset = SearchDataSources.string(sent, "skillsetName");
        if (dataSources.find(scope.cloud(), scope.service(), dataSource).isEmpty()) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "This indexer refers to a data source '"
                    + dataSource + "' that doesn't exist"));
        }
        Optional<Map<String, Object>> index = indexes.find(scope.cloud(), scope.service(), targetIndex);
        if (index.isEmpty()) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "This indexer refers to a target index '"
                    + targetIndex + "' that doesn't exist"));
        }
        if (skillset != null && skillsets.find(scope.cloud(), scope.service(), skillset).isEmpty()) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "This indexer refers to a skillset '"
                    + skillset + "' that doesn't exist"));
        }
        Set<String> fieldNames = SearchDocuments.fields(index.get()).stream()
                .map(field -> (String) field.get("name")).collect(Collectors.toSet());
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("name", sent.get("name"));
        resource.put("description", SearchDataSources.string(sent, "description"));
        resource.put("dataSourceName", dataSource);
        resource.put("skillsetName", skillset);
        resource.put("targetIndexName", targetIndex);
        if (sent.get("disabled") != null && !(sent.get("disabled") instanceof Boolean)) {
            throw new Refused(SearchErrors.cannotConvert(sent.get("disabled"), "Edm.Boolean"));
        }
        resource.put("disabled", sent.get("disabled"));
        resource.put("schedule", schedule(SearchDataSources.object(sent, "schedule")));
        resource.put("parameters", parameters(SearchDataSources.object(sent, "parameters")));
        resource.put("fieldMappings", mappings(sent.get("fieldMappings"), false, fieldNames));
        resource.put("outputFieldMappings", mappings(sent.get("outputFieldMappings"), true, fieldNames));
        resource.put("encryptionKey", SearchDataSources.object(sent, "encryptionKey"));
        resource.put("cache", SearchDataSources.object(sent, "cache"));
        return resource;
    }

    private static String required(Map<String, Object> sent, String property) {
        String value = SearchDataSources.string(sent, property);
        if (value == null || value.isBlank()) {
            throw SearchDataSources.refuse("The indexer needs a '" + property + "'.");
        }
        return value;
    }

    /** A schedule as stored: its {@code interval}, between 5 minutes and a day, and a {@code startTime}. */
    private static Map<String, Object> schedule(Map<String, Object> sent) {
        if (sent == null) {
            return null;
        }
        Duration interval;
        try {
            interval = Duration.parse(String.valueOf(sent.get("interval")));
        } catch (DateTimeParseException e) {
            throw SearchDataSources.refuse("The schedule's 'interval' must be a duration such as 'PT1H'.");
        }
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw SearchDataSources.refuse("The schedule's 'interval' must be between 5 minutes and 1 day.");
        }
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("interval", sent.get("interval"));
        Object start = sent.get("startTime");
        if (start != null) {
            Instant parsed;
            try {
                parsed = Instant.parse(String.valueOf(start));
            } catch (DateTimeParseException e) {
                throw SearchDataSources.refuse("The schedule's 'startTime' must be a date and time.");
            }
            // Edm.DateTimeOffset's range, which also keeps the schedule's arithmetic in range.
            if (parsed.isBefore(FIRST_START) || !parsed.isBefore(LAST_START)) {
                throw SearchDataSources.refuse("The schedule's 'startTime' must be between the years 1 and 9999.");
            }
        }
        schedule.put("startTime", start == null ? Instant.now().toString() : start);
        return schedule;
    }

    /** A whole number in Int32's range, as the spec types the parameters, or a refusal. */
    private static int int32(Object value) {
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                // Refused below.
            }
        }
        throw new Refused(SearchErrors.cannotConvert(value, "Edm.Int32"));
    }

    /** Parameters as recorded: each one, unset as {@code null}, and {@code configuration} as an object. */
    private static Map<String, Object> parameters(Map<String, Object> sent) {
        if (sent == null) {
            return null;
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        for (String name : List.of("batchSize", "maxFailedItems", "maxFailedItemsPerBatch")) {
            Object value = sent.get(name);
            if (value != null) {
                int number = int32(value);
                int least = "batchSize".equals(name) ? 1 : -1;
                if (number < least) {
                    throw SearchDataSources.refuse("The indexer parameter '" + name + "' must be at least " + least
                            + (least < 0 ? " (-1 for no limit)." : "."));
                }
                value = number;
            }
            parameters.put(name, value);
        }
        Map<String, Object> configuration = SearchDataSources.object(sent, "configuration");
        parameters.put("configuration", configuration == null ? new LinkedHashMap<>() : configuration);
        return parameters;
    }

    private static List<Map<String, Object>> mappings(Object sent, boolean output, Set<String> fieldNames) {
        if (sent == null) {
            return List.of();
        }
        if (!(sent instanceof List<?> list)) {
            throw new Refused(SearchErrors.invalid("Field mappings must be an array."));
        }
        List<Map<String, Object>> mappings = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> mapping = SearchIndexerMappings.normalise(item, output);
            String target = (String) mapping.get("targetFieldName");
            if (!fieldNames.contains(target)) {
                throw SearchDataSources.refuse("The " + (output ? "output " : "") + "field mapping's target field '"
                        + target + "' doesn't exist in the target index.");
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    /** A stored indexer as the api-version answers it; {@code cache} is a preview property. */
    private static Map<String, Object> answer(Map<String, Object> stored, String apiVersion) {
        Map<String, Object> answer = new LinkedHashMap<>(stored);
        answer.remove("cache");
        if (SearchDataPlane.ApiVersion.since(apiVersion, null, "2021-04-30")) {
            answer.put("cache", stored.get("cache"));
        }
        return answer;
    }

    /** A created or changed indexer runs unless disabled, and its schedule is armed again; a deleted one stops. */
    private void changed(Scope scope, Optional<Entry> written, String name) {
        String key = statusKey(scope.cloud(), scope.service(), name);
        cancelSchedule(key);
        if (written.isEmpty()) {
            synchronized (statusLock) {
                running.remove(key);
                storage.delete(key);
            }
            return;
        }
        Map<String, Object> indexer = written.get().resource();
        arm(scope.cloud(), scope.service(), indexer);
        if (!Boolean.TRUE.equals(indexer.get("disabled"))) {
            start(scope.cloud(), scope.service(), name);
        }
    }

    // ── The lifecycle of the service ─────────────────────────────────────────

    int count(String cloud, String service) {
        return crud.count(cloud, service);
    }

    /** Forgets the indexers of a service and their status: its ARM resource was deleted. */
    void deleteAll(String cloud, String service) {
        String prefix = STATUS_PREFIX + cloud.toLowerCase(Locale.ROOT) + SEP + service.toLowerCase(Locale.ROOT) + SEP;
        forget(prefix);
        crud.deleteAll(cloud, service);
    }

    /** Forgets every indexer and status: {@code POST /_floci/state/reset}. */
    void clear() {
        forget(STATUS_PREFIX);
        crud.clear();
    }

    private void forget(String prefix) {
        schedules.keySet().stream().filter(key -> key.startsWith(prefix)).toList().forEach(this::cancelSchedule);
        synchronized (statusLock) {
            Set<String> doomed = storage.keys().stream().filter(key -> key.startsWith(prefix))
                    .collect(Collectors.toSet());
            running.keySet().removeIf(key -> key.startsWith(prefix));
            if (!doomed.isEmpty()) {
                storage.apply(StorageBatch.of(Map.of(), doomed));
            }
        }
    }

    // ── Schedules ────────────────────────────────────────────────────────────

    /** Arms an indexer's schedule: its next run is the first {@code startTime + k * interval} from now. */
    private void arm(String cloud, String service, Map<String, Object> indexer) {
        Map<String, Object> schedule = SearchDataSources.map(indexer.get("schedule"));
        if (schedule.isEmpty() || Boolean.TRUE.equals(indexer.get("disabled"))) {
            return;
        }
        Duration interval;
        Instant start;
        try {
            interval = Duration.parse(String.valueOf(schedule.get("interval")));
            start = Instant.parse(String.valueOf(schedule.get("startTime")));
        } catch (DateTimeParseException e) {
            return;
        }
        Instant now = Instant.now();
        Instant next = start;
        if (next.isBefore(now)) {
            long periods = Duration.between(start, now).toMillis() / interval.toMillis() + 1;
            next = start.plusMillis(periods * interval.toMillis());
        }
        String name = (String) indexer.get("name");
        String key = statusKey(cloud, service, name);
        schedules.put(key, timer.scheduleAtFixedRate(() -> start(cloud, service, name),
                Duration.between(now, next).toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS));
    }

    private void cancelSchedule(String key) {
        ScheduledFuture<?> scheduled = schedules.remove(key);
        if (scheduled != null) {
            scheduled.cancel(false);
        }
    }

    // ── Runs ─────────────────────────────────────────────────────────────────

    /**
     * Starts a run in the background, or asks for another after the one going. A run left from before the indexer
     * was deleted or the state reset does not count: the new indexer gets a run of its own.
     */
    void start(String cloud, String service, String name) {
        String key = statusKey(cloud, service, name);
        Run run;
        Instant now = Instant.now();
        synchronized (statusLock) {
            // A run asked for as the indexer is deleted (a timer's tick, a search.run) starts nothing.
            if (crud.find(cloud, service, name).isEmpty()) {
                return;
            }
            Run going = running.get(key);
            if (going != null) {
                going.again = true;
                return;
            }
            run = new Run();
            running.put(key, run);
            updateStatus(cloud, service, name, status -> push(status, result(IN_PROGRESS, now, null)));
        }
        runner.execute(() -> runLoop(cloud, service, name, key, run, now));
    }

    private void runLoop(String cloud, String service, String name, String key, Run run, Instant first) {
        Instant start = first;
        try {
            while (true) {
                try {
                    runOnce(cloud, service, name, key, run, start);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Search: the run of indexer {0} of service {1} failed", name, service);
                    finish(cloud, service, name, key, run, start, failed(start, "The run failed: "
                            + e.getMessage()), null);
                }
                Instant next = Instant.now();
                synchronized (statusLock) {
                    if (running.get(key) != run || !run.again) {
                        // Removed under the same lock that saw no run asked for, so a later ask starts a new run.
                        running.remove(key, run);
                        return;
                    }
                    run.again = false;
                    updateStatus(cloud, service, name, status -> push(status, result(IN_PROGRESS, next, null)));
                }
                start = next;
            }
        } finally {
            // Whatever ended the loop, the indexer can run again.
            synchronized (statusLock) {
                running.remove(key, run);
            }
        }
    }

    /**
     * What a run works out once for all its items: the field mappings and the fields they fill, the skills it runs
     * in their order, and the key field of each index it projects into.
     */
    private record Prepared(List<Map<String, Object>> fieldMappings, Set<String> mapped,
                            List<Map<String, Object>> plan, Map<String, Optional<String>> keyFields) {

        static Prepared of(Map<String, Object> indexer, Optional<Map<String, Object>> skillset) {
            List<Map<String, Object>> fieldMappings = mappings(indexer.get("fieldMappings"));
            Set<String> mapped = new HashSet<>();
            fieldMappings.forEach(mapping -> mapped.add((String) mapping.get("targetFieldName")));
            return new Prepared(fieldMappings, mapped, skillset.map(SearchSkills::plan).orElse(List.of()),
                    new HashMap<>());
        }
    }

    /**
     * Everything one run tallies. Every error and warning is counted, and the first {@link #MAX_DIAGNOSTICS} of each
     * are kept for the status, so a run over a large source keeps a bounded status.
     */
    private static final class Tally {
        int processed;
        int failed;
        int failedInBatch;
        boolean unprocessable;
        /** The items of the batch that failed: one item fails once, however many of its documents fail. */
        final Set<Item> failedItems = Collections.newSetFromMap(new IdentityHashMap<>());

        void startBatch() {
            failedInBatch = 0;
            failedItems.clear();
        }

        void fail(Item item, String key, String name, String message, int statusCode) {
            if (failedItems.add(item)) {
                fail(key, name, message, statusCode);
            }
        }
        final List<Map<String, Object>> errors = new ArrayList<>();
        final List<Map<String, Object>> warnings = new ArrayList<>();

        void fail(String key, String name, String message, int statusCode) {
            failed++;
            failedInBatch++;
            if (errors.size() < MAX_DIAGNOSTICS) {
                errors.add(error(key, name, message, statusCode));
            }
        }

        void warn(String key, String name, String message) {
            if (warnings.size() < MAX_DIAGNOSTICS) {
                warnings.add(warning(key, name, message));
            }
        }
    }

    private void runOnce(String cloud, String service, String name, String key, Run run, Instant start) {
        Optional<Entry> found = crud.find(cloud, service, name);
        if (found.isEmpty()) {
            return;
        }
        Map<String, Object> indexer = found.get().resource();
        Map<String, Object> status = readStatus(cloud, service, name);
        String mark = status.get("mark") instanceof String text ? text : null;
        Optional<DataSource> source = dataSources.find(cloud, service, (String) indexer.get("dataSourceName"));
        if (source.isEmpty()) {
            finish(cloud, service, name, key, run, start, failed(start, "The data source '"
                    + indexer.get("dataSourceName") + "' does not exist."), null);
            return;
        }
        String targetIndex = (String) indexer.get("targetIndexName");
        Optional<Map<String, Object>> index = indexes.find(cloud, service, targetIndex);
        if (index.isEmpty()) {
            finish(cloud, service, name, key, run, start, failed(start, "The target index '" + targetIndex
                    + "' does not exist."), null);
            return;
        }
        Optional<Map<String, Object>> skillset = Optional.empty();
        if (indexer.get("skillsetName") instanceof String skillsetName) {
            skillset = skillsets.find(cloud, service, skillsetName);
            if (skillset.isEmpty()) {
                finish(cloud, service, name, key, run, start, failed(start, "The skillset '" + skillsetName
                        + "' does not exist."), null);
                return;
            }
        }
        Map<String, Object> parameters = SearchDataSources.map(indexer.get("parameters"));
        Map<String, Object> configuration = SearchDataSources.map(parameters.get("configuration"));
        SearchIndexerSources.Read read;
        try {
            read = sources.read(cloud, source.get(), configuration, mark);
        } catch (SearchIndexerSources.Unavailable e) {
            finish(cloud, service, name, key, run, start, failed(start, e.getMessage()), null);
            return;
        }

        Tally tally = new Tally();
        skillset.ifPresent(set -> SearchSkills.skipped(set).forEach(skill -> tally.warn(null,
                "Enrichment." + skill.get("name"), "Could not execute skill: floci-az does not run skills of type '"
                        + skill.get("@odata.type") + "'.")));

        int batchSize = parameters.get("batchSize") instanceof Number number && number.intValue() > 0
                ? number.intValue() : isBlob(source.get()) ? BLOB_BATCH_SIZE : OTHER_BATCH_SIZE;
        int maxFailed = parameters.get("maxFailedItems") instanceof Number number ? number.intValue() : 0;
        int maxFailedPerBatch = parameters.get("maxFailedItemsPerBatch") instanceof Number number
                ? number.intValue() : 0;
        boolean failOnUnprocessable = Boolean.TRUE.equals(configuration.get("failOnUnprocessableDocument"));
        List<Map<String, Object>> fields = SearchDocuments.fields(index.get());
        String keyField = fields.stream().filter(field -> Boolean.TRUE.equals(field.get("key")))
                .map(field -> (String) field.get("name")).findFirst().orElse("");
        BooleanSupplier current = () -> running.get(key) == run;
        Prepared prepared = Prepared.of(indexer, skillset);
        String stopped = null;
        // In an ordered source, every item up to the position before the last one seen is in: a run that stops
        // starts the next one there.
        Long seen = null;
        Long before = null;
        Long checkpoint = null;
        Iterator<Item> items = read.items();
        while (stopped == null && items.hasNext()) {
            if (!current.getAsBoolean()) {
                return;
            }
            List<Item> batch = new ArrayList<>(Math.min(batchSize, OTHER_BATCH_SIZE));
            while (batch.size() < batchSize && items.hasNext()) {
                batch.add(items.next());
            }
            tally.startBatch();
            if (!writeBatch(cloud, service, indexer, read, skillset, prepared, fields, keyField, batch, tally,
                    current)) {
                return;
            }
            if (maxFailedPerBatch >= 0 && tally.failedInBatch > maxFailedPerBatch) {
                stopped = "There were " + tally.failedInBatch + " failed items in one batch, more than"
                        + " 'maxFailedItemsPerBatch' (" + maxFailedPerBatch + ") allows.";
            } else if (maxFailed >= 0 && tally.failed > maxFailed) {
                stopped = "There were " + tally.failed + " failed items, more than 'maxFailedItems' (" + maxFailed
                        + ") allows.";
            } else if (failOnUnprocessable && tally.unprocessable) {
                stopped = "A document could not be processed, and 'failOnUnprocessableDocument' is set.";
            } else {
                for (Item item : batch) {
                    if (item.position() != null) {
                        if (seen != null && item.position() > seen) {
                            before = seen;
                        }
                        seen = item.position();
                    }
                }
                checkpoint = before;
            }
        }
        Map<String, Object> result = result(stopped == null ? SUCCESS : TRANSIENT_FAILURE, start, stopped);
        result.put("endTime", Instant.now().toString());
        result.put("itemsProcessed", tally.processed);
        result.put("itemsFailed", tally.failed);
        result.put("errors", tally.errors);
        result.put("warnings", tally.warnings);
        boolean blob = isBlob(source.get());
        Instant lastFull = status.get("lastFullEnumerationStartTime") instanceof String text ? Instant.parse(text)
                : NEVER;
        result.put("initialTrackingState", initialTracking(blob, lastFull, start, mark));
        Instant newFull = mark == null ? start : lastFull;
        String kept = stopped != null && checkpoint != null ? checkpoint.toString() : null;
        result.put("finalTrackingState", finalTracking(blob, newFull, start, stopped == null ? read.mark()
                : kept != null ? kept : mark));
        finish(cloud, service, name, key, run, start, result, stopped == null ? new Tracking(read.mark(),
                newFull) : kept != null ? new Tracking(kept, lastFull) : null);
    }

    private static boolean isBlob(DataSource source) {
        return SearchDataSources.AZURE_BLOB.equals(source.type()) || SearchDataSources.ADLS_GEN2.equals(source.type());
    }

    /**
     * One batch of items: each mapped, enriched and projected, then the parents written together.
     *
     * @param current whether the run still stands; checked again as each write commits
     * @return false when the run no longer stands and stopped writing
     */
    private boolean writeBatch(String cloud, String service, Map<String, Object> indexer,
                               SearchIndexerSources.Read read, Optional<Map<String, Object>> skillset,
                               Prepared prepared, List<Map<String, Object>> fields, String keyField,
                               List<Item> batch, Tally tally, BooleanSupplier current) {
        String targetIndex = (String) indexer.get("targetIndexName");
        List<IndexerAction> actions = new ArrayList<>();
        List<Item> written = new ArrayList<>();
        Map<String, List<IndexerAction>> projected = new LinkedHashMap<>();
        Map<String, List<Item>> projectedFrom = new LinkedHashMap<>();
        Set<String> names = fields.stream().map(field -> (String) field.get("name")).collect(Collectors.toSet());
        for (Item item : batch) {
            tally.processed++;
            if (item.error() != null) {
                tally.fail(item, item.name(), item.error().name(), item.error().message(), 400);
                tally.unprocessable |= SearchIndexerSources.UNPARSABLE.equals(item.error().name());
                continue;
            }
            if (item.warning() != null) {
                tally.warn(item.name(), item.warning().name(), item.warning().message());
            }
            try {
                Map<String, Object> document = mapFields(prepared, read, item, names, keyField);
                if (item.deleted()
                        && item.document().get(SearchIndexerSources.DOCUMENT_KEY_PREFIX) instanceof String prefix
                        && !prepared.mapped().contains(keyField)) {
                    // A blob read one-to-many: every document it gave goes, under the keys made from its path.
                    for (String gone : documents.keysStartingWith(cloud, service, targetIndex, prefix)) {
                        actions.add(new IndexerAction(true, Map.of(keyField, gone)));
                        written.add(item);
                    }
                    continue;
                }
                if (item.deleted()) {
                    if (document.get(keyField) == null) {
                        throw new SearchIndexerMappings.MappingFailed("The document has no value for the key field '"
                                + keyField + "', so it cannot be deleted.");
                    }
                    actions.add(new IndexerAction(true, Map.of(keyField, document.get(keyField))));
                    written.add(item);
                    continue;
                }
                if (skillset.isPresent()) {
                    Node root = SearchSkills.tree(item.document());
                    for (SearchSkills.Warning warning : skills.run(prepared.plan(), root)) {
                        tally.warn(item.name(), "Enrichment." + warning.skill(), warning.message());
                    }
                    for (Map<String, Object> mapping : mappings(indexer.get("outputFieldMappings"))) {
                        Object value = SearchSkills.value(root, (String) mapping.get("sourceFieldName"));
                        if (value != null) {
                            document.put((String) mapping.get("targetFieldName"),
                                    SearchIndexerMappings.apply(mapping, value));
                        }
                    }
                    if (document.get(keyField) == null && SearchSkills.projects(skillset.get())) {
                        throw new SearchIndexerMappings.MappingFailed("The document has no value for the key field '"
                                + keyField + "', which its projected documents take as their parent's key.");
                    }
                    String parentKey = String.valueOf(document.get(keyField));
                    for (Projected child : SearchSkills.project(skillset.get(), root, parentKey)) {
                        projected.computeIfAbsent(child.targetIndex(), target -> new ArrayList<>())
                                .add(new IndexerAction(false, childDocument(cloud, service, prepared, child,
                                        parentKey)));
                        projectedFrom.computeIfAbsent(child.targetIndex(), target -> new ArrayList<>()).add(item);
                    }
                    if (SearchSkills.skipsParents(skillset.get())) {
                        continue;
                    }
                }
                actions.add(new IndexerAction(false, document));
                written.add(item);
            } catch (SkillFailed e) {
                fail(tally, item, "Enrichment." + (e.skill() == null ? "Expression" : e.skill()), e.getMessage());
            } catch (SearchIndexerMappings.MappingFailed e) {
                fail(tally, item, "FieldMapping", e.getMessage());
            }
        }
        if (!write(cloud, service, targetIndex, actions, written, tally, current)) {
            return false;
        }
        for (Map.Entry<String, List<IndexerAction>> children : projected.entrySet()) {
            if (!write(cloud, service, children.getKey(), children.getValue(), projectedFrom.get(children.getKey()),
                    tally, current)) {
                return false;
            }
        }
        return true;
    }

    /** A projected document with its key: the parent's, then the projection's own suffix. */
    private Map<String, Object> childDocument(String cloud, String service, Prepared prepared, Projected child,
                                              String parentKey) {
        Map<String, Object> document = new LinkedHashMap<>(child.document());
        prepared.keyFields().computeIfAbsent(child.targetIndex(), target -> indexes.find(cloud, service, target)
                .flatMap(definition -> SearchDocuments.fields(definition).stream()
                        .filter(field -> Boolean.TRUE.equals(field.get("key")))
                        .map(field -> (String) field.get("name")).findFirst()))
                .ifPresent(name -> document.putIfAbsent(name, parentKey + "_" + child.keySuffix()));
        return document;
    }

    /** Writes actions to an index; false when the run no longer stands, so nothing was written. */
    private boolean write(String cloud, String service, String index, List<IndexerAction> actions, List<Item> items,
                          Tally tally, BooleanSupplier current) {
        if (actions.isEmpty()) {
            return current.getAsBoolean();
        }
        List<IndexerOutcome> outcomes;
        try {
            outcomes = documents.indexerBatch(cloud, service, index, actions, current);
        } catch (Refused refused) {
            String message = SearchDocuments.errorMessage(refused.response());
            for (Item item : items) {
                fail(tally, item, "Indexing", message);
            }
            return true;
        }
        if (outcomes == null) {
            return false;
        }
        for (int i = 0; i < outcomes.size(); i++) {
            IndexerOutcome outcome = outcomes.get(i);
            if (!outcome.succeeded()) {
                tally.fail(items.get(i), outcome.key() == null ? items.get(i).name() : outcome.key(), "Indexing",
                        outcome.errorMessage(), outcome.statusCode());
            }
        }
        return true;
    }

    private static void fail(Tally tally, Item item, String name, String message) {
        tally.fail(item, item.name(), name, message, 400);
    }

    /**
     * An item's fields as the index takes them: each source field the index has a field of that name for, then the
     * {@code fieldMappings}, then the key from the source's default key field when neither fills it, base 64
     * encoded where Learn says the source's is.
     */
    private static Map<String, Object> mapFields(Prepared prepared, SearchIndexerSources.Read read, Item item,
                                                 Set<String> names, String keyField) {
        Map<String, Object> document = new LinkedHashMap<>();
        List<Map<String, Object>> mappings = prepared.fieldMappings();
        Set<String> mapped = prepared.mapped();
        item.document().forEach((field, value) -> {
            if (names.contains(field) && !mapped.contains(field)) {
                document.put(field, value);
            }
        });
        for (Map<String, Object> mapping : mappings) {
            Object value = item.document().get((String) mapping.get("sourceFieldName"));
            document.put((String) mapping.get("targetFieldName"), SearchIndexerMappings.apply(mapping, value));
        }
        // A key the source has under the key field's own name is kept, unless it is the default key field.
        boolean ownKey = document.get(keyField) != null && !keyField.equals(read.defaultKeyField());
        if (!mapped.contains(keyField) && !ownKey) {
            Object key = item.document().get(read.defaultKeyField());
            if (key != null) {
                document.put(keyField, read.encodeKey() ? SearchIndexerMappings.base64Encode(String.valueOf(key), true)
                        : key);
            }
        }
        return document;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mappings(Object stored) {
        return stored instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    /** What a successful run moves the change tracking to. */
    private record Tracking(String mark, Instant lastFullEnumeration) {
    }

    /** Stores a run's result in place of its {@code inProgress} entry, unless the indexer went meanwhile. */
    private void finish(String cloud, String service, String name, String key, Run run, Instant start,
                        Map<String, Object> result, Tracking tracking) {
        synchronized (statusLock) {
            if (running.get(key) != run || crud.find(cloud, service, name).isEmpty()) {
                return;
            }
            updateStatus(cloud, service, name, status -> {
                List<Map<String, Object>> history = new ArrayList<>(history(status));
                history.removeIf(entry -> IN_PROGRESS.equals(entry.get("status"))
                        && start.toString().equals(entry.get("startTime")));
                history.addFirst(result);
                status.put("history", history.size() > MAX_HISTORY ? history.subList(0, MAX_HISTORY) : history);
                status.put("lastAttemptedEnumerationStartTime", start.toString());
                // A reset while the run went keeps its effect: the next run reads everything again.
                boolean resetSince = status.get("resetAt") instanceof String at && !Instant.parse(at).isBefore(start);
                if (tracking != null && !resetSince) {
                    status.put("mark", tracking.mark());
                    status.put("lastFullEnumerationStartTime", tracking.lastFullEnumeration().toString());
                }
            });
        }
        // Azure gives an indexer a new ETag after a run, as the recordings show.
        crud.update(cloud, service, name, indexer -> indexer);
        LOG.infov("Search: indexer {0} of service {1} ran: {2}", name, service, result.get("status"));
    }

    // ── Status records ───────────────────────────────────────────────────────

    /** An execution result in the recorded shape. */
    private static Map<String, Object> result(String status, Instant start, String errorMessage) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("errorMessage", errorMessage);
        result.put("startTime", start.toString());
        result.put("endTime", null);
        result.put("itemsProcessed", 0);
        result.put("itemsFailed", 0);
        result.put("initialTrackingState", null);
        result.put("finalTrackingState", null);
        result.put("errors", List.of());
        result.put("warnings", List.of());
        result.put("metrics", null);
        return result;
    }

    private static Map<String, Object> failed(Instant start, String message) {
        Map<String, Object> result = result(TRANSIENT_FAILURE, start, message);
        result.put("endTime", Instant.now().toString());
        return result;
    }

    private static Map<String, Object> error(String key, String name, String message, int statusCode) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("key", key);
        error.put("errorMessage", message);
        error.put("statusCode", statusCode);
        error.put("name", name);
        error.put("details", null);
        error.put("documentationLink", null);
        return error;
    }

    private static Map<String, Object> warning(String key, String name, String message) {
        Map<String, Object> warning = new LinkedHashMap<>();
        warning.put("key", key);
        warning.put("message", message);
        warning.put("name", name);
        warning.put("details", null);
        warning.put("documentationLink", null);
        return warning;
    }

    /**
     * The tracking state a run starts from, as a JSON string in the recorded shape: a blob indexer's
     * {@code nameHighWaterMark} is null, as recorded; the others carry their {@code highWaterMark}.
     */
    private static String initialTracking(boolean blob, Instant lastFull, Instant attempted, String mark) {
        String third = blob ? "  \"nameHighWaterMark\": null\r\n" : "  \"highWaterMark\": " + quoted(mark) + "\r\n";
        return "{\r\n  \"lastFullEnumerationStartTime\": \"" + lastFull + "\",\r\n"
                + "  \"lastAttemptedEnumerationStartTime\": \"" + attempted + "\",\r\n" + third + "}";
    }

    private static String finalTracking(boolean blob, Instant lastFull, Instant attempted, String mark) {
        return "{\"LastFullEnumerationStartTime\":\"" + lastFull + "\",\"LastAttemptedEnumerationStartTime\":\""
                + attempted + "\"," + (blob ? "\"NameHighWaterMark\":null" : "\"HighWaterMark\":" + quoted(mark))
                + "}";
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void push(Map<String, Object> status, Map<String, Object> entry) {
        List<Map<String, Object>> history = new ArrayList<>(history(status));
        history.addFirst(entry);
        status.put("history", history.size() > MAX_HISTORY ? history.subList(0, MAX_HISTORY) : history);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> history(Map<String, Object> status) {
        return status.get("history") instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static String statusKey(String cloud, String service, String name) {
        return STATUS_PREFIX + cloud.toLowerCase(Locale.ROOT) + SEP + service.toLowerCase(Locale.ROOT) + SEP
                + name.toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readStatus(String cloud, String service, String name) {
        return storage.get(statusKey(cloud, service, name)).map(stored -> {
            try {
                return (Map<String, Object>) MAPPER.readValue(stored.data(), LinkedHashMap.class);
            } catch (JacksonException e) {
                throw new IllegalStateException("The stored indexer status " + stored.key() + " is not readable", e);
            }
        }).orElseGet(LinkedHashMap::new);
    }

    private void updateStatus(String cloud, String service, String name,
                              Consumer<Map<String, Object>> change) {
        String key = statusKey(cloud, service, name);
        synchronized (statusLock) {
            Map<String, Object> status = new LinkedHashMap<>(readStatus(cloud, service, name));
            change.accept(status);
            try {
                storage.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(status), Map.of(), Instant.now(),
                        null));
            } catch (JacksonException e) {
                throw new IllegalStateException("An indexer status could not be written as JSON", e);
            }
        }
    }
}
