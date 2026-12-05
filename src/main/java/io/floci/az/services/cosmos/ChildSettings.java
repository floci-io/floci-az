package io.floci.az.services.cosmos;

import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.storage.StorageBackend;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What the ARM PUT of a SQL database or container sent that the data plane does not keep: its {@code options}, its
 * throughput, and for a container its partition key version and analytical store TTL.
 *
 * <p>Kept under the data plane's own identity of the resource, not its ARM id: ARM ids compare names without case,
 * while the data plane tells a container {@code Items} from one called {@code items}, so each needs its own entry.
 * The keys, {@code db|{account}|{database}} and {@code coll|{account}|{database}|{container}} with each name
 * URL-encoded, do not start with {@code /}, so the ARM stores sharing the backend never read them.
 *
 * <p>An entry names the {@code _rid} of the resource it was written for. One whose resource was deleted and created
 * again through the data plane, which never saw the entry, is not answered.
 */
final class ChildSettings {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final String DATABASE = "db|";
    private static final String CONTAINER = "coll|";

    private final StorageBackend<String, StoredObject> backend;

    ChildSettings(StorageBackend<String, StoredObject> backend) {
        this.backend = backend;
    }

    static String databaseKey(String account, String database) {
        return DATABASE + segment(account) + "|" + segment(database);
    }

    static String containerKey(String account, String database, String container) {
        return CONTAINER + segment(account) + "|" + segment(database) + "|" + segment(container);
    }

    /** The settings of the resource whose data-plane record is {@code record}, empty when there are none. */
    Map<String, Object> of(String key, Map<String, Object> record) {
        return backend.get(key).map(ChildSettings::decode)
                .filter(stored -> Objects.equals(stored.get("rid"), record.get("_rid")))
                .orElse(Map.of());
    }

    void put(String key, Map<String, Object> settings) {
        try {
            backend.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(settings), Map.of(), Instant.now(),
                    null));
        } catch (JacksonException e) {
            throw new IllegalStateException("Cosmos DB settings " + key + " could not be written", e);
        }
    }

    void delete(String key) {
        backend.delete(key);
    }

    /** The database's settings and those of its containers. */
    void deleteDatabase(String account, String database) {
        backend.delete(databaseKey(account, database));
        deleteStartingWith(CONTAINER + segment(account) + "|" + segment(database) + "|");
    }

    void deleteAccount(String account) {
        deleteStartingWith(DATABASE + segment(account) + "|");
        deleteStartingWith(CONTAINER + segment(account) + "|");
    }

    /** Every entry: {@code POST /_floci/state/reset}. */
    void clear() {
        deleteStartingWith(DATABASE);
        deleteStartingWith(CONTAINER);
    }

    private void deleteStartingWith(String prefix) {
        List<String> keys = backend.keys().stream().filter(key -> key.startsWith(prefix)).toList();
        keys.forEach(backend::delete);
    }

    /** A name as one key segment: its case kept, and a {@code |} in it unable to end the segment. */
    private static String segment(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> decode(StoredObject object) {
        try {
            return MAPPER.readValue(object.data(), MAP);
        } catch (JacksonException e) {
            return Map.of();
        }
    }
}
