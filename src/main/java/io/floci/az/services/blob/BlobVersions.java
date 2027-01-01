package io.floci.az.services.blob;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Blob versioning
 * (<a href="https://learn.microsoft.com/en-us/azure/storage/blobs/versioning-overview">Microsoft Learn</a>), for the
 * accounts whose {@code blobServices/default} sets {@code isVersioningEnabled}. The current version is the blob's own
 * record, which carries its version ID in its metadata; each previous version is a record of its own, never written
 * again. Turning versioning off keeps the versions there are and makes no new ones.
 *
 * <p>Callers hold the lease monitor, as every blob write does.
 */
final class BlobVersions {

    /** The version ID of a stored blob, absent from one written without versioning. */
    static final String ID_KEY = "VersionId";
    /** {@code __} keeps the previous versions out of the container and blob listings. */
    static final String PREFIX = "__version__:";
    /** Azure's version IDs count in 100 nanosecond ticks. */
    private static final long TICK_NANOS = 100;
    private static final DateTimeFormatter ID_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Pattern ID = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{7}Z");
    /** The {@code :} and the ID that end the key of a previous version. */
    private static final int ID_SUFFIX_LENGTH = 1 + ID_FORMAT.format(Instant.EPOCH).length();

    private final StorageBackend<String, StoredObject> store;
    private final BlobSoftDelete softDelete;
    private final Set<String> accounts = ConcurrentHashMap.newKeySet();
    private Instant lastId = Instant.EPOCH;

    BlobVersions(StorageBackend<String, StoredObject> store, BlobSoftDelete softDelete) {
        this.store = store;
        this.softDelete = softDelete;
    }

    void setEnabled(String accountName, boolean enabled) {
        String account = accountName.toLowerCase(Locale.ROOT);
        if (enabled) {
            accounts.add(account);
        } else {
            accounts.remove(account);
        }
    }

    boolean enabled(String accountName) {
        return accounts.contains(accountName.toLowerCase(Locale.ROOT));
    }

    void clear() {
        accounts.clear();
    }

    /** The version ID of {@code blob}, or null when it was written without versioning. */
    static String idOf(StoredObject blob) {
        return blob.metadata().get(ID_KEY);
    }

    /**
     * Whether a blob of type {@code blobType} may become the current state of {@code blobKey}. "All versions of a blob
     * must be the same blob type", so not while a version of another type is there, the one it would replace included.
     */
    boolean accepts(String accountName, String blobKey, Optional<StoredObject> existing, String blobType) {
        if (existing.isPresent() && (idOf(existing.get()) != null || enabled(accountName))
                && !isOfType(existing.get(), blobType)) {
            return false;
        }
        return previousOf(blobKey).allMatch(version -> isOfType(version, blobType));
    }

    /** Undelete Blob, next to the blob and the versions that are there. */
    void undelete(String blobKey) {
        softDelete.restore(blobKey, store.get(blobKey).or(() -> previousOf(blobKey).findFirst()));
    }

    private Stream<StoredObject> previousOf(String blobKey) {
        String prefix = PREFIX + blobKey + ":";
        return store.keys().stream()
                .filter(key -> key.startsWith(prefix) && ID.matcher(key.substring(prefix.length())).matches())
                .flatMap(key -> store.get(key).stream());
    }

    private static boolean isOfType(StoredObject blob, String blobType) {
        return blobType.equalsIgnoreCase(blob.metadata().getOrDefault("BlobType", "BlockBlob"));
    }

    /**
     * Writes {@code blob} as the current state of {@code blobKey} and keeps the state it replaces as a previous
     * version, or without versioning as a soft-deleted snapshot, in one write with the deletion of {@code discarded}.
     * Returns the stored blob.
     */
    StoredObject write(String accountName, String blobKey, Optional<StoredObject> existing, StoredObject blob,
                       Set<String> discarded) {
        Map<String, StoredObject> writes = new HashMap<>();
        Set<String> deletes = new HashSet<>(discarded);
        if (existing.isEmpty()) {
            softDelete.makeWay(accountName, blobKey, blob, enabled(accountName), writes, deletes);
        } else if (!isVersion(accountName, existing.get())) {
            softDelete.keepOverwritten(accountName, blobKey, existing.get(), writes);
        }
        return write(accountName, blobKey, existing, blob, writes, deletes);
    }

    /**
     * Writes {@code blob} over {@code existing} for an operation that leaves the content alone, which blob soft delete
     * "doesn't protect against": the state it replaces is only kept as a version.
     */
    StoredObject update(String accountName, String blobKey, Optional<StoredObject> existing, StoredObject blob) {
        return write(accountName, blobKey, existing, blob, new HashMap<>(), Set.of());
    }

    private StoredObject write(String accountName, String blobKey, Optional<StoredObject> existing, StoredObject blob,
                               Map<String, StoredObject> writes, Set<String> discarded) {
        boolean enabled = enabled(accountName);
        existing.filter(replaced -> isVersion(accountName, replaced))
                .ifPresent(replaced -> keep(blobKey, replaced, writes));
        StoredObject current = withId(blob, enabled ? nextId() : null);
        if (writes.isEmpty() && discarded.isEmpty()) {
            store.put(blobKey, current);
            return current;
        }
        writes.put(blobKey, current);
        store.apply(StorageBatch.of(writes, discarded));
        return current;
    }

    /**
     * Deletes the current state of {@code blobKey}, which becomes a previous version when it is a version. "The soft
     * delete retention period doesn't apply to the deleted blob" then. Returns whether it is soft-deleted.
     */
    boolean deleteCurrent(String accountName, String blobKey, StoredObject blob) {
        if (!isVersion(accountName, blob)) {
            return softDelete.delete(accountName, Set.of(blobKey));
        }
        Map<String, StoredObject> writes = new HashMap<>();
        keep(blobKey, blob, writes);
        store.apply(StorageBatch.of(writes, Set.of(blobKey)));
        return false;
    }

    /**
     * Where version {@code versionId} of {@code blobKey} is stored: the blob's own key for the current version. The
     * key of a version that does not exist holds nothing.
     */
    String key(String blobKey, String versionId) {
        return isCurrent(blobKey, versionId) ? blobKey : versionKey(blobKey, versionId);
    }

    /**
     * Version {@code versionId} of {@code blobKey}. The current state is checked and returned in one read, and a write
     * keeps the version it replaces in the same batch, so a read next to a write never gets another version.
     */
    Optional<StoredObject> find(String blobKey, String versionId) {
        return store.get(blobKey).filter(blob -> versionId.equals(idOf(blob)))
                .or(() -> store.get(versionKey(blobKey, versionId)));
    }

    boolean isCurrent(String blobKey, String versionId) {
        return store.get(blobKey).map(BlobVersions::idOf).filter(versionId::equals).isPresent();
    }

    /** The previous versions of the blobs whose key starts with {@code blobKeyPrefix}. */
    List<StoredObject> previous(String blobKeyPrefix) {
        String prefix = PREFIX + blobKeyPrefix;
        return store.keys().stream()
                .filter(key -> key.startsWith(prefix) && key.length() - ID_SUFFIX_LENGTH >= prefix.length())
                .flatMap(key -> store.get(key).stream())
                .toList();
    }

    /** Whether {@code blob} stays as a previous version once it is replaced or deleted. */
    private boolean isVersion(String accountName, StoredObject blob) {
        return idOf(blob) != null || enabled(accountName);
    }

    /** A blob written before versioning was on has no version ID: it is kept under its creation time, as in Azure. */
    private void keep(String blobKey, StoredObject blob, Map<String, StoredObject> writes) {
        String id = idOf(blob);
        if (id == null) {
            Instant created = BlobServiceHandler.creationTime(blob);
            while (store.get(versionKey(blobKey, ID_FORMAT.format(created))).isPresent()
                    || softDelete.holds(versionKey(blobKey, ID_FORMAT.format(created)))) {
                created = created.plusNanos(TICK_NANOS);
            }
            id = ID_FORMAT.format(created);
        }
        writes.put(versionKey(blobKey, id), withId(blob, id));
    }

    private String nextId() {
        Instant now = Instant.now();
        lastId = now.isAfter(lastId.plusNanos(TICK_NANOS)) ? now : lastId.plusNanos(TICK_NANOS);
        return ID_FORMAT.format(lastId);
    }

    /**
     * The ID has a fixed length, so the key of one blob's version is never another blob's, whatever the names contain.
     * A {@code versionId} that is not an ID names no version: its key is the bare prefix, which holds nothing.
     */
    private static String versionKey(String blobKey, String versionId) {
        return ID.matcher(versionId).matches() ? PREFIX + blobKey + ":" + versionId : PREFIX;
    }

    private static StoredObject withId(StoredObject blob, String versionId) {
        Map<String, String> metadata = new HashMap<>(blob.metadata());
        if (versionId == null) {
            metadata.remove(ID_KEY);
        } else {
            metadata.put(ID_KEY, versionId);
        }
        return new StoredObject(blob.key(), blob.data(), metadata, blob.lastModified(), blob.etag());
    }
}
