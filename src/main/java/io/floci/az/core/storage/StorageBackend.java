package io.floci.az.core.storage;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Generic storage abstraction. Implementations: memory, wal, persistent, hybrid.
 *
 * @param <K> key type
 * @param <V> value type
 */
public interface StorageBackend<K, V> {

    void put(K key, V value);

    Optional<V> get(K key);

    void delete(K key);

    /**
     * Return a new mutable list of values whose keys pass the filter. Callers may sort,
     * filter, or otherwise mutate the returned list without affecting the underlying store.
     */
    List<V> scan(Predicate<K> keyFilter);

    /** Return all keys in this store. */
    Set<K> keys();

    default boolean isEmpty() {
        return keys().isEmpty();
    }

    /**
     * Applies the batch as one write: writers are serialised, deletes run before puts, and where the
     * backend's on-disk format has a batch record (the WAL's), a reload sees all of it or none of it.
     * Readers are not isolated from it: {@code get}, {@code scan} and {@code keys} read the live map
     * without a lock, so a concurrent reader can see the batch's deletes before its puts. An empty batch
     * changes no entries. The default throws {@link UnsupportedOperationException}; every backend here
     * overrides it.
     */
    default void apply(StorageBatch<K, V> batch) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support batches");
    }

    /** Persist data to disk if applicable. */
    void flush();

    /** Load data from disk on startup. */
    void load();

    /** Clear all data. */
    void clear();

    /** Atomically removes and returns the value, so a concurrent caller can never observe it twice. */
    Optional<V> remove(K key);

    /** Applies related puts and deletes as one durable mutation: {@code apply(StorageBatch.of(puts, deletes))}. */
    default void applyBatch(Map<K, V> puts, Set<K> deletes) {
        apply(StorageBatch.of(puts, deletes));
    }
}
