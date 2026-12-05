package io.floci.az.core.storage;

import io.floci.az.core.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Hybrid storage: in-memory reads with async flush to disk.
 * Writes go to memory immediately, then flushed to disk periodically.
 */
public class HybridStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(HybridStorage.class);

    private final ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final Object mutationLock = new Object();

    public HybridStorage(Path filePath, TypeReference<Map<K, V>> typeReference, long flushIntervalMs) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = JacksonConfig.isoDateMapperBuilder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "hybrid-storage-flush");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleAtFixedRate(this::flushIfDirty, flushIntervalMs, flushIntervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void put(K key, V value) {
        synchronized (mutationLock) {
            store.put(key, value);
            dirty.set(true);
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        synchronized (mutationLock) {
            store.remove(key);
            dirty.set(true);
        }
    }

    // Writers are serialised, but get, scan and keys read the map without locking, so a
    // concurrent reader can see the deletes applied before the puts.
    @Override
    public void apply(StorageBatch<K, V> batch) {
        synchronized (mutationLock) {
            batch.deletes().forEach(store::remove);
            store.putAll(batch.puts());
            dirty.set(true);
        }
    }

    @Override
    public Optional<V> remove(K key) {
        Optional<V> removed = Optional.ofNullable(store.remove(key));
        removed.ifPresent(v -> dirty.set(true));
        return removed;
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public void flush() {
        persistToDisk();
    }

    @Override
    public void load() {
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            store.clear();
            store.putAll(data);
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            LOG.errorv(e, "Failed to load data from {0}", filePath);
        }
    }

    @Override
    public void clear() {
        store.clear();
        // Write through rather than waiting for the scheduler, as persistent and wal do. A caller
        // that clears is usually resetting between test runs and may stop the emulator straight
        // after; a deferred write would let the next load restore the state the reset removed.
        // persistToDisk() re-marks dirty if the write fails, so the scheduler still retries.
        persistToDisk();
    }

    public void shutdown() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        flush();
    }

    private void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            persistToDisk();
        }
    }

    private void persistToDisk() {
        synchronized (mutationLock) {
            try {
                Files.createDirectories(filePath.getParent());
                Path tempFile = filePath.resolveSibling(filePath.getFileName() + ".tmp");
                objectMapper.writeValue(tempFile.toFile(), store);
                Files.move(tempFile, filePath,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                LOG.debugv("Flushed {0} entries to {1}", store.size(), filePath);
            } catch (JacksonException | IOException e) {
                LOG.errorv(e, "Failed to persist data to {0}", filePath);
                dirty.set(true);
            }
        }
    }
}
