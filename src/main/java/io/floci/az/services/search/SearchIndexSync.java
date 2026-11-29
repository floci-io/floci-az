package io.floci.az.services.search;

import io.floci.az.services.search.SearchSolrManager.Engine;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Brings an index's Solr collection up to date with storage just before it is queried. Storage is the source of
 * truth; a collection is a derived copy that can always be built again.
 *
 * <ul>
 *   <li>A collection that does not exist yet in the running container, or was built from another definition of the
 *       index (or an older {@link SearchSolrSchema#MAPPING_VERSION}), or from other versions of the synonym maps
 *       its fields name, is built from scratch: created, given its schema and synonym files, and filled with every
 *       stored document. So an index update, which may change analyzers or similarity, rebuilds its collection, and
 *       so do a synonym map update and a new container.</li>
 *   <li>Otherwise only the documents {@link SearchChanges} recorded since the last query are sent again, as they are
 *       now in storage: added, or deleted when storage no longer has them.</li>
 *   <li>The collections of deleted indexes are deleted on a background thread, started by the delete itself and
 *       after each query, and only in a container already running: a delete never starts Solr. One whose delete
 *       fails is tried again after the next query. An index deleted and created again is rebuilt by its next
 *       query.</li>
 * </ul>
 *
 * <p>A query runs inside {@link #locked} for its index, which covers reading the definition, catching up and the
 * Solr query itself: a query never sees its collection rebuilt under it, and never builds it from a definition an
 * index update has replaced. Queries of different indexes do not wait for each other.
 */
@ApplicationScoped
public class SearchIndexSync {

    private static final Logger LOG = Logger.getLogger(SearchIndexSync.class);

    /** Solr could not be used: the engine is disabled, did not start, or stopped answering. */
    static final class Unavailable extends RuntimeException {
        Unavailable(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * A collection as it was built: in which container, from which definition and versions of its synonym maps (an
     * ETag by map name, absent for a map the service did not have), under which mapping, with which configset files.
     */
    private record Built(long generation, String collection, Map<String, Object> definition,
                         Map<String, String> synonymEtags, int mapping, Map<String, String> files) {
    }

    /**
     * A build Solr refused (a {@code 400}): of this definition and these synonym maps, in this container. Until one
     * of them changes, a query answers {@code 503} at once instead of building the collection again, which would
     * delete it, reindex every document and fail the same way.
     */
    private record Refusal(long generation, Map<String, Object> definition, Map<String, String> synonymEtags,
                           String message) {
    }

    /** The collection of a deleted index, still to be deleted from the container it was built in. */
    private record Orphan(String indexId, long generation) {
    }

    private final SearchSolrManager manager;
    private final SearchSolrClient client;
    private final SearchChanges changes;
    private final SearchDocuments documents;
    private final SearchSynonymMaps synonymMaps;
    /** By index id; an entry changes only under its index's lock. */
    private final Map<String, Built> built = new ConcurrentHashMap<>();
    /** By index id; an entry changes only under its index's lock. */
    private final Map<String, Refusal> refused = new ConcurrentHashMap<>();
    /** The lock of each index id. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final ExecutorService retirer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "floci-az-search-retire");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean retirementScheduled = new AtomicBoolean();
    /** Set by each request for a retirement, so one made while a retirement runs is not lost. */
    private final AtomicBoolean retirementRequested = new AtomicBoolean();
    /** By collection name. Guarded by itself; an entry is deleted from Solr under its index's lock. */
    private final Map<String, Orphan> orphans = new HashMap<>();

    @Inject
    public SearchIndexSync(SearchSolrManager manager, SearchSolrClient client, SearchChanges changes,
                           SearchDocuments documents, SearchSynonymMaps synonymMaps) {
        this.manager = manager;
        this.client = client;
        this.changes = changes;
        this.documents = documents;
        this.synonymMaps = synonymMaps;
    }

    /**
     * Runs a query of an index under its lock. The collections of deleted indexes are deleted in the background, so
     * a slow delete never holds up a query.
     */
    <T> T locked(String cloud, String service, String index, Supplier<T> query) {
        scheduleRetirement();
        synchronized (lock(SearchChanges.indexId(cloud, service, index))) {
            return query.get();
        }
    }

    /**
     * Makes the collection of an index current and answers the engine and the collection to query. The caller holds
     * the index's lock ({@link #locked}) and read {@code definition} under it.
     *
     * @throws Unavailable when Solr cannot be used
     */
    Target current(String cloud, String service, String index, Map<String, Object> definition) {
        Engine engine = available();
        String id = SearchChanges.indexId(cloud, service, index);
        try {
            forgetEarlierContainers(engine);
            if (changes.takeDropped(id)) {
                // Deleted and created again since its collection was built: what that holds is not this index's.
                built.remove(id);
                refused.remove(id);
            }
            Built existing = built.get(id);
            Built target = existing;
            Map<String, String> synonymEtags = synonymEtags(cloud, service, definition);
            boolean sameBuild = existing != null && existing.generation() == engine.generation()
                    && existing.definition().equals(definition)
                    && existing.mapping() == SearchSolrSchema.MAPPING_VERSION;
            if (sameBuild && !existing.synonymEtags().equals(synonymEtags)
                    && existing.synonymEtags().keySet().equals(synonymEtags.keySet())) {
                // Only the rules of its maps changed: they apply to queries alone, so no document is sent again.
                target = refreshSynonyms(engine, id, existing, cloud, service, index, definition);
                catchUp(engine, target, cloud, service, index, definition);
            } else if (!sameBuild || !existing.synonymEtags().equals(synonymEtags)) {
                Refusal refusal = refused.get(id);
                if (refusal != null && refusal.generation() == engine.generation()
                        && refusal.definition().equals(definition) && refusal.synonymEtags().equals(synonymEtags)) {
                    throw new Unavailable(refusal.message());
                }
                target = rebuild(engine, id, existing, cloud, service, index, definition, synonymEtags);
            } else {
                catchUp(engine, existing, cloud, service, index, definition);
            }
            // The local record: a query of another index that loses the engine may clear the map meanwhile.
            return new Target(engine, target.collection());
        } catch (SearchSolrClient.SolrUnreachable e) {
            lost(engine);
            throw new Unavailable("The Solr sidecar stopped answering: " + e.getMessage());
        } catch (SearchSolrClient.SolrError e) {
            // A collection left half built is built again by the next query, unless Solr refused it (Refusal).
            built.remove(id);
            throw new Unavailable("The Solr sidecar refused to index " + index + ": " + e.getMessage());
        }
    }

    /**
     * The running engine, starting it if need be.
     *
     * @throws Unavailable when Solr cannot be used
     */
    Engine available() {
        return manager.await().orElseThrow(() -> new Unavailable(unavailableMessage()));
    }

    /**
     * Solr stopped answering while a query ran: forget what was built in that container (not in a newer one), so the
     * next query starts and fills a new one.
     */
    void lost(Engine engine) {
        built.values().removeIf(entry -> entry.generation() <= engine.generation());
        synchronized (orphans) {
            orphans.values().removeIf(orphan -> orphan.generation() <= engine.generation());
        }
        manager.lost(engine);
    }

    /** The engine and collection a query runs against. */
    record Target(Engine engine, String collection) {
    }

    /** A deleted index's collection is deleted without waiting for a query, which may never come. */
    @PostConstruct
    void listenForDrops() {
        changes.onIndexesDropped(this::scheduleRetirement);
    }

    @PreDestroy
    void shutdown() {
        retirer.shutdownNow();
    }

    private Object lock(String indexId) {
        return locks.computeIfAbsent(indexId, id -> new Object());
    }

    private void scheduleRetirement() {
        boolean pending;
        synchronized (orphans) {
            pending = !orphans.isEmpty();
        }
        if (!pending && changes.droppedIndexes().isEmpty()) {
            return;
        }
        // Requested before it is scheduled: a retirement already running sees the request when it finishes.
        retirementRequested.set(true);
        startRetirement();
    }

    private void startRetirement() {
        if (!retirementScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            retirer.execute(() -> {
                try {
                    while (retirementRequested.getAndSet(false)) {
                        manager.running().ifPresent(this::retireDropped);
                    }
                } finally {
                    retirementScheduled.set(false);
                }
                if (retirementRequested.get()) {
                    // Requested after the loop's last check.
                    startRetirement();
                }
            });
        } catch (RejectedExecutionException e) {
            // Shutting down.
            retirementScheduled.set(false);
        }
    }

    /**
     * On the background thread: deletes the collections of deleted indexes, each under its index's lock; a failure
     * is tried again after the next query.
     */
    private void retireDropped(Engine engine) {
        for (String id : changes.droppedIndexes()) {
            synchronized (lock(id)) {
                if (!changes.takeDropped(id)) {
                    // A query of the index created again took it, and rebuilt the collection.
                    continue;
                }
                refused.remove(id);
                Built gone = built.remove(id);
                if (gone != null) {
                    synchronized (orphans) {
                        orphans.put(gone.collection(), new Orphan(id, gone.generation()));
                    }
                }
            }
        }
        Map<String, Orphan> pending;
        synchronized (orphans) {
            pending = new HashMap<>(orphans);
        }
        for (Map.Entry<String, Orphan> entry : pending.entrySet()) {
            synchronized (lock(entry.getValue().indexId())) {
                synchronized (orphans) {
                    if (orphans.get(entry.getKey()) != entry.getValue()) {
                        // Built again meanwhile, which deleted it first.
                        continue;
                    }
                }
                try {
                    if (entry.getValue().generation() == engine.generation()) {
                        client.deleteCollection(engine.baseUrl(), entry.getKey());
                    }
                    synchronized (orphans) {
                        orphans.remove(entry.getKey());
                    }
                } catch (RuntimeException e) {
                    LOG.warnv("Search: the Solr collection {0} of a deleted index could not be deleted yet: {1}",
                            entry.getKey(), e.getMessage());
                    return;
                }
            }
        }
    }

    // ── Under the index's lock ───────────────────────────────────────────────

    private void forgetEarlierContainers(Engine engine) {
        built.values().removeIf(entry -> entry.generation() < engine.generation());
    }

    private Built rebuild(Engine engine, String id, Built existing, String cloud, String service, String index,
                          Map<String, Object> definition, Map<String, String> synonymEtags) {
        try {
            return build(engine, id, existing, cloud, service, index, definition);
        } catch (SearchSolrClient.SolrError e) {
            if (e.status() == 400) {
                String message = "The Solr sidecar refused to build index " + index + ": " + e.getMessage();
                refused.put(id, new Refusal(engine.generation(), definition, synonymEtags, message));
                LOG.warnv("Search: {0}; its queries answer 503 until the index or its synonym maps change", message);
            }
            throw e;
        }
    }

    /**
     * Writes the new rules of an index's synonym maps over their files and reloads the collection, which reads them
     * again: Azure updates a map "without disrupting query and indexing workloads". A map whose rules came out the
     * same (an update that sent the same rules) is not written, and with none written there is no reload. A map
     * created or deleted since the build changes the schema, which {@link #rebuild} handles.
     */
    private Built refreshSynonyms(Engine engine, String id, Built existing, String cloud, String service,
                                  String index, Map<String, Object> definition) {
        Map<String, SearchSynonymMaps.Rules> synonyms = synonyms(cloud, service, definition);
        if (!synonyms.keySet().equals(existing.synonymEtags().keySet())) {
            return rebuild(engine, id, existing, cloud, service, index, definition, etags(synonyms));
        }
        Map<String, String> rules = new HashMap<>();
        synonyms.forEach((name, map) -> rules.put(name, map.synonyms()));
        Map<String, String> files = SearchSolrSchema.schema(definition, rules).files();
        int written = 0;
        for (Map.Entry<String, String> file : files.entrySet()) {
            if (!file.getValue().equals(existing.files().get(file.getKey()))) {
                client.uploadFile(engine.baseUrl(), existing.collection(), file.getKey(), file.getValue());
                written++;
            }
        }
        if (written > 0) {
            client.reloadCollection(engine.baseUrl(), existing.collection());
            LOG.infov("Search: reloaded the Solr collection of index {0} in service {1} with new synonym rules",
                    index, service);
        }
        Built done = new Built(existing.generation(), existing.collection(), definition, etags(synonyms),
                existing.mapping(), files);
        built.put(id, done);
        return done;
    }

    private Built build(Engine engine, String id, Built existing, String cloud, String service, String index,
                        Map<String, Object> definition) {
        built.remove(id);
        String collection = SearchSolrSchema.collection(cloud, service, index);
        if (existing != null && !existing.collection().equals(collection)) {
            client.deleteCollection(engine.baseUrl(), existing.collection());
        }
        // Also when nothing is recorded: a build that failed half way, or a deleted index of the same name, leaves
        // its collection behind.
        client.deleteCollection(engine.baseUrl(), collection);
        synchronized (orphans) {
            orphans.remove(collection);
        }
        // Taken before storage is read: a document written after this is recorded again and sent by the next query.
        changes.takeDocuments(id);
        // The rules as they are now, with their ETags, so what is recorded is what was built.
        Map<String, SearchSynonymMaps.Rules> synonyms = synonyms(cloud, service, definition);
        Map<String, String> rules = new HashMap<>();
        synonyms.forEach((name, map) -> rules.put(name, map.synonyms()));
        SearchSolrSchema.Schema schema = SearchSolrSchema.schema(definition, rules);
        client.createCollection(engine.baseUrl(), collection, SearchSolrSchema.BASE_CONFIG_SET, schema.files());
        if (!schema.commands().isEmpty()) {
            client.schema(engine.baseUrl(), collection, schema.commands());
        }
        SearchSolrSchema.Layout layout = SearchSolrSchema.layout(definition);
        List<Map<String, Object>> adds = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> document : documents.stored(cloud, service, index).entrySet()) {
            adds.add(SearchSolrSchema.document(layout, document.getKey(), document.getValue()));
        }
        int count = adds.size();
        client.update(engine.baseUrl(), collection, adds, List.of());
        Built done = new Built(engine.generation(), collection, definition, etags(synonyms),
                SearchSolrSchema.MAPPING_VERSION, schema.files());
        built.put(id, done);
        refused.remove(id);
        LOG.infov("Search: built the Solr collection of index {0} in service {1} ({2} documents)", index, service,
                count);
        return done;
    }

    /** The synonym maps the fields of an index name, as the service holds them now; a missing map is left out. */
    private Map<String, SearchSynonymMaps.Rules> synonyms(String cloud, String service,
                                                          Map<String, Object> definition) {
        Map<String, SearchSynonymMaps.Rules> found = new HashMap<>();
        for (SearchSolrSchema.TextField field : SearchSolrSchema.textFields(definition)) {
            if (field.synonymMap() != null && !found.containsKey(field.synonymMap())) {
                synonymMaps.find(cloud, service, field.synonymMap())
                        .ifPresent(rules -> found.put(field.synonymMap(), rules));
            }
        }
        return found;
    }

    /** The ETags of the synonym maps the fields of an index name, read without their rules. */
    private Map<String, String> synonymEtags(String cloud, String service, Map<String, Object> definition) {
        Map<String, String> found = new HashMap<>();
        for (SearchSolrSchema.TextField field : SearchSolrSchema.textFields(definition)) {
            String map = field.synonymMap();
            if (map != null && !found.containsKey(map)) {
                synonymMaps.etag(cloud, service, map).ifPresent(etag -> found.put(map, etag));
            }
        }
        return found;
    }

    private static Map<String, String> etags(Map<String, SearchSynonymMaps.Rules> synonyms) {
        Map<String, String> etags = new HashMap<>();
        synonyms.forEach((name, rules) -> etags.put(name, rules.etag()));
        return etags;
    }

    private void catchUp(Engine engine, Built existing, String cloud, String service, String index,
                         Map<String, Object> definition) {
        Set<String> keys = changes.takeDocuments(SearchChanges.indexId(cloud, service, index));
        if (keys.isEmpty()) {
            return;
        }
        SearchSolrSchema.Layout layout = SearchSolrSchema.layout(definition);
        Map<String, Map<String, Object>> present = documents.stored(cloud, service, index, keys);
        List<Map<String, Object>> adds = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> document : present.entrySet()) {
            adds.add(SearchSolrSchema.document(layout, document.getKey(), document.getValue()));
        }
        // Deleting a document by its key deletes its child documents too, and adding it replaces them.
        Set<String> deletes = new HashSet<>(keys);
        deletes.removeAll(present.keySet());
        try {
            client.update(engine.baseUrl(), existing.collection(), adds, deletes);
        } catch (RuntimeException e) {
            // Sent again by the next query.
            changes.documentsChanged(SearchChanges.indexId(cloud, service, index), keys);
            throw e;
        }
    }

    private String unavailableMessage() {
        return manager.enabled()
                ? "The Solr sidecar that serves Azure AI Search queries is not running. It needs Docker; see the"
                        + " floci-az log for why it did not start."
                : "Azure AI Search queries are served by a Solr sidecar, which is turned off"
                        + " (floci-az.services.search.engine.enabled=false).";
    }
}
