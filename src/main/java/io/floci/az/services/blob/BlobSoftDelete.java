package io.floci.az.services.blob;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Blob soft delete
 * (<a href="https://learn.microsoft.com/en-us/azure/storage/blobs/soft-delete-blob-overview">Microsoft Learn</a>). A
 * deleted blob, snapshot or version moves from its key to a key of its own, where no other operation finds it, with
 * the end of its retention: a later change of the policy does not move that end.
 *
 * <p>Callers hold the lease monitor, as every blob write does.
 */
final class BlobSoftDelete {

    /** {@code __} keeps what is deleted out of the container and blob listings; the live key follows. */
    static final String PREFIX = "__deleted__:";
    private static final String DELETED_TIME = "DeletedTime";
    private static final String RETAINED_UNTIL = "RetainedUntil";
    private static final List<String> KINDS = List.of("", BlobServiceHandler.SNAPSHOT_PREFIX, BlobVersions.PREFIX);

    private final StorageBackend<String, StoredObject> store;
    private final Predicate<String> hierarchicalNamespace;
    private final Clock clock;
    /**
     * The end of the retention of each stored key, so that only what is soft-deleted is read and not the whole store.
     * Read from the store at the first use. An entry whose key the store no longer holds is dropped at its end.
     */
    private Map<String, Instant> ends;

    BlobSoftDelete(StorageBackend<String, StoredObject> store, Predicate<String> hierarchicalNamespace, Clock clock) {
        this.store = store;
        this.hierarchicalNamespace = hierarchicalNamespace;
        this.clock = clock;
    }

    /**
     * A soft-deleted blob, snapshot or version.
     *
     * @param key           where it was, and where Undelete Blob puts it back
     * @param blob          as it was
     * @param remainingDays the whole days left of its retention
     */
    record Deleted(String key, StoredObject blob, Instant time, long remainingDays) {

        /** The time of a deleted snapshot, which its key ends with; null for a blob or version. */
        String snapshot() {
            return key.startsWith(BlobServiceHandler.SNAPSHOT_PREFIX)
                    ? key.substring(containerPrefix(key).length() + blob.key().length() + 1) : null;
        }

        /** The ID of a deleted version; null for a blob or snapshot, though a snapshot repeats the ID of its blob. */
        String versionId() {
            return key.startsWith(BlobVersions.PREFIX) ? BlobVersions.idOf(blob) : null;
        }
    }

    /** The setting as last set, on or off; empty when the account never had one. */
    Optional<BlobDeleteRetention> setting(String accountName) {
        return store.get(policyKey(accountName)).map(stored -> BlobDeleteRetention.fromFields(stored.metadata()));
    }

    /** The policy deletes follow now. An account with a hierarchical namespace keeps the setting without effect. */
    Optional<BlobDeleteRetention> policy(String accountName) {
        return setting(accountName).filter(BlobDeleteRetention::enabled)
                .filter(policy -> !hierarchicalNamespace.test(accountName));
    }

    void set(String accountName, BlobDeleteRetention policy) {
        String key = policyKey(accountName);
        store.put(key, new StoredObject(key, new byte[0], policy.toFields(), clock.instant(), ""));
    }

    void remove(String accountName) {
        store.delete(policyKey(accountName));
    }

    /** Deletes what {@code keys} hold, for good without a policy. Returns whether it is kept. */
    boolean delete(String accountName, Collection<String> keys) {
        Map<String, StoredObject> writes = new HashMap<>();
        keys.forEach(key -> store.get(key).ifPresent(blob -> keep(accountName, key, blob, writes)));
        if (!keys.isEmpty()) {
            store.apply(StorageBatch.of(writes, Set.copyOf(keys)));
        }
        return policy(accountName).isPresent();
    }

    /** Adds {@code blob}, deleted from {@code key}, to {@code writes} when the account has a policy. */
    boolean keep(String accountName, String key, StoredObject blob, Map<String, StoredObject> writes) {
        Optional<BlobDeleteRetention> policy = policy(accountName);
        policy.ifPresent(retention -> {
            Instant now = clock.instant();
            Map<String, String> metadata = new HashMap<>(blob.metadata());
            metadata.put(DELETED_TIME, now.toString());
            metadata.put(RETAINED_UNTIL, now.plus(retention.days(), ChronoUnit.DAYS).toString());
            retain(key, withMetadata(blob, metadata), writes);
        });
        return policy.isPresent();
    }

    /** Overwriting a blob "automatically creates a soft-deleted snapshot of the blob's state prior to the write". */
    void keepOverwritten(String accountName, String blobKey, StoredObject blob, Map<String, StoredObject> writes) {
        keep(accountName, snapshotKey(blobKey, nextSnapshot(blobKey)), blob, writes);
    }

    /**
     * Makes way for a new blob where one is soft-deleted: the deleted one becomes a soft-deleted snapshot, with the
     * retention it has. Learn: "If the blob is of a different type, the operation permanently deletes all existing
     * soft-deleted data", which holds without versioning.
     */
    void makeWay(String accountName, String blobKey, StoredObject blob, boolean versioning,
                 Map<String, StoredObject> writes, Set<String> deletes) {
        Optional<StoredObject> deleted = store.get(PREFIX + blobKey).filter(this::retained);
        if (deleted.isEmpty()) {
            return;
        }
        if (!versioning && policy(accountName).isPresent() && !typeOf(blob).equals(typeOf(deleted.get()))) {
            of(blobKey).forEach(data -> deletes.add(PREFIX + data.key()));
            return;
        }
        deletes.add(PREFIX + blobKey);
        retain(snapshotKey(blobKey, nextSnapshot(blobKey)), deleted.get(), writes);
    }

    /**
     * {@link #makeWay} after a write that did not call it: a Data Lake create or rename puts a path where a blob is
     * soft-deleted.
     */
    void makeWayForWritten() {
        ends().keySet().forEach(storedKey -> {
            String key = storedKey.substring(PREFIX.length());
            if (!key.startsWith(BlobServiceHandler.SNAPSHOT_PREFIX) && !key.startsWith(BlobVersions.PREFIX)
                    && store.get(key).isPresent()) {
                store.get(storedKey).ifPresent(deleted -> {
                    Map<String, StoredObject> writes = new HashMap<>();
                    retain(snapshotKey(key, nextSnapshot(key)), deleted, writes);
                    store.apply(StorageBatch.of(writes, Set.of(storedKey)));
                });
            }
        });
    }

    private void retain(String key, StoredObject deleted, Map<String, StoredObject> writes) {
        writes.put(PREFIX + key, deleted);
        ends().put(PREFIX + key, endOf(deleted));
    }

    /** The time of a new snapshot of {@code blobKey}: one that no other snapshot has, deleted or not. */
    String nextSnapshot(String blobKey) {
        Instant time = clock.instant();
        while (store.get(snapshotKey(blobKey, time.toString())).isPresent()
                || holds(snapshotKey(blobKey, time.toString()))) {
            time = time.plusNanos(1_000);
        }
        return time.toString();
    }

    boolean holds(String key) {
        return store.get(PREFIX + key).isPresent();
    }

    /** Whether {@code storedKey} holds something soft-deleted in the container of {@code containerPrefix}. */
    boolean isIn(String storedKey, String containerPrefix) {
        return KINDS.stream().anyMatch(kind -> storedKey.startsWith(PREFIX + kind + containerPrefix));
    }

    /** What is soft-deleted in the container whose blob keys start with {@code containerPrefix}. */
    List<Deleted> in(String containerPrefix) {
        return ends().keySet().stream()
                .filter(key -> isIn(key, containerPrefix))
                .flatMap(key -> read(key).stream())
                .toList();
    }

    /** The soft-deleted blob of {@code blobKey} with its soft-deleted snapshots and versions. */
    List<Deleted> of(String blobKey) {
        String container = containerPrefix(blobKey);
        String name = blobKey.substring(container.length());
        return in(container).stream().filter(deleted -> name.equals(deleted.blob().key())).toList();
    }

    /**
     * Undelete Blob: everything soft-deleted of {@code blobKey} goes back to where it was. "All versions of a blob must
     * be the same blob type", so versions of another type than {@code existing} stay soft-deleted. Without it, the type
     * is that of the soft-deleted blob or else of its latest version.
     *
     * @param existing the blob, or one of its versions, that is there
     */
    void restore(String blobKey, Optional<StoredObject> existing) {
        List<Deleted> all = of(blobKey);
        Optional<String> type = existing.or(() -> find(blobKey))
                .or(() -> all.stream().filter(deleted -> deleted.versionId() != null)
                        .max(Comparator.comparing(Deleted::versionId)).map(Deleted::blob))
                .map(BlobSoftDelete::typeOf);
        Map<String, StoredObject> writes = new HashMap<>();
        Set<String> deletes = new HashSet<>();
        all.stream()
                .filter(deleted -> deleted.versionId() == null || type.equals(Optional.of(typeOf(deleted.blob()))))
                .forEach(deleted -> {
                    writes.put(deleted.key(), deleted.blob());
                    deletes.add(PREFIX + deleted.key());
                });
        if (!writes.isEmpty()) {
            store.apply(StorageBatch.of(writes, deletes));
        }
    }

    /** What is soft-deleted at {@code key}. */
    Optional<StoredObject> find(String key) {
        return read(PREFIX + key).map(Deleted::blob);
    }

    /** Permanently deletes what is soft-deleted at {@code key}. */
    void purge(String key) {
        store.delete(PREFIX + key);
    }

    /** Drops what is past its retention, the next time something is deleted, restored or listed. */
    void dropExpired() {
        Instant now = clock.instant();
        ends().forEach((key, end) -> {
            if (!end.isAfter(now)) {
                store.delete(key);
                ends().remove(key);
            }
        });
    }

    /** Forgets what was soft-deleted, for a store that was cleared. */
    synchronized void clear() {
        ends = null;
    }

    private synchronized Map<String, Instant> ends() {
        if (ends == null) {
            ends = new ConcurrentHashMap<>();
            store.keys().stream().filter(key -> key.startsWith(PREFIX))
                    .forEach(key -> store.get(key).ifPresent(deleted -> ends.put(key, endOf(deleted))));
        }
        return ends;
    }

    /** Empty past the retention, and between a Data Lake write to its path and {@link #makeWayForWritten}. */
    private Optional<Deleted> read(String storedKey) {
        String key = storedKey.substring(PREFIX.length());
        return store.get(storedKey).filter(this::retained).filter(stored -> store.get(key).isEmpty()).map(stored -> {
            Map<String, String> metadata = new HashMap<>(stored.metadata());
            Instant time = Instant.parse(metadata.remove(DELETED_TIME));
            Instant until = Instant.parse(metadata.remove(RETAINED_UNTIL));
            return new Deleted(key, withMetadata(stored, metadata), time,
                    Duration.between(clock.instant(), until).toDays());
        });
    }

    private boolean retained(StoredObject deleted) {
        return endOf(deleted).isAfter(clock.instant());
    }

    private static Instant endOf(StoredObject deleted) {
        return Instant.parse(deleted.metadata().get(RETAINED_UNTIL));
    }

    /** {@code [kind]account/container/}: a blob name may hold more slashes, an account and a container none. */
    private static String containerPrefix(String key) {
        return key.substring(0, key.indexOf('/', key.indexOf('/') + 1) + 1);
    }

    private static String snapshotKey(String blobKey, String snapshot) {
        return BlobServiceHandler.SNAPSHOT_PREFIX + blobKey + ":" + snapshot;
    }

    private static String policyKey(String accountName) {
        return BlobServiceHandler.SERVICE_PROPS_PREFIX + accountName.toLowerCase(Locale.ROOT) + "/deleteRetentionPolicy";
    }

    private static String typeOf(StoredObject blob) {
        return blob.metadata().getOrDefault("BlobType", "BlockBlob");
    }

    private static StoredObject withMetadata(StoredObject blob, Map<String, String> metadata) {
        return new StoredObject(blob.key(), blob.data(), metadata, blob.lastModified(), blob.etag());
    }
}
