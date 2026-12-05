package io.floci.az.core.storage;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Puts and deletes applied together. Deletes run first, so a key in both ends up put.
 *
 * <p>Both halves are unmodifiable copies, so later changes to the caller's map or collection do not
 * reach the batch. The copies keep the iteration order they were given: {@link WalStorage} writes
 * the entries of its batch record in that order, so keeping it keeps the record byte for byte what
 * the same call has always written. Null keys and values are rejected.
 *
 * @param puts    entries to write, after the deletes
 * @param deletes keys to remove, before the puts
 * @param <K>     key type
 * @param <V>     value type
 */
public record StorageBatch<K, V>(Map<K, V> puts, Set<K> deletes) {

    public StorageBatch {
        Objects.requireNonNull(puts, "puts");
        Objects.requireNonNull(deletes, "deletes");
        Map<K, V> putsCopy = new LinkedHashMap<>();
        puts.forEach((key, value) -> putsCopy.put(
                Objects.requireNonNull(key, "put key"), Objects.requireNonNull(value, "put value")));
        Set<K> deletesCopy = new LinkedHashSet<>();
        for (K key : deletes) {
            deletesCopy.add(Objects.requireNonNull(key, "delete key"));
        }
        puts = Collections.unmodifiableMap(putsCopy);
        deletes = Collections.unmodifiableSet(deletesCopy);
    }

    public static <K, V> StorageBatch<K, V> of(Map<K, V> puts, Collection<K> deletes) {
        Objects.requireNonNull(deletes, "deletes");
        return new StorageBatch<>(puts, deletes instanceof Set<K> set ? set : new LinkedHashSet<>(deletes));
    }

    public static <K, V> StorageBatch<K, V> puts(Map<K, V> puts) {
        return new StorageBatch<>(puts, Set.of());
    }

    public static <K, V> StorageBatch<K, V> deletes(Collection<K> deletes) {
        return of(Map.of(), deletes);
    }

    public boolean isEmpty() {
        return puts.isEmpty() && deletes.isEmpty();
    }
}
