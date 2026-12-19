package io.floci.az.services.arm;

import io.floci.az.core.StoredObject;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What the tags API keeps for a subscription itself: the subscription's tags and its predefined tag names, each with
 * its predefined values. Both belong to the subscription, so they are written through to the
 * {@link AzureDirectory#STORE directory} store, which holds the subscription, and survive a restart with it under the
 * directory's storage mode. Resource group and resource tags are not kept here: they live on the group and the
 * resource.
 *
 * <p>One entry per subscription, {@code subscriptiontags/{id}} with the id lowercased, as subscription ids are
 * case-insensitive. A subscription with no tags and no predefined names has no entry.
 */
@ApplicationScoped
public class SubscriptionTagStore implements Resettable {

    private static final Logger LOG = Logger.getLogger(SubscriptionTagStore.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String PREFIX = "subscriptiontags/";

    /** Null when memory-only (tests). */
    private final StorageBackend<String, StoredObject> store;

    /** Guarded by {@code this}; keyed by the lowercased subscription id. */
    private final Map<String, Entry> entries = new HashMap<>();

    @Inject
    public SubscriptionTagStore(StorageFactory storageFactory) {
        this(storageFactory.create(AzureDirectory.STORE));
    }

    /** For tests: tags over an explicit backend, or memory-only for a null one. */
    public SubscriptionTagStore(StorageBackend<String, StoredObject> store) {
        this.store = store;
        load();
    }

    /** The subscription's tags, in the order they were written; empty when it has none. */
    public synchronized Map<String, String> tags(String subscriptionId) {
        Entry entry = entries.get(key(subscriptionId));
        return entry == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(entry.tags));
    }

    /** Replaces the subscription's tags; an empty map removes them. */
    public synchronized void setTags(String subscriptionId, Map<String, String> tags) {
        Entry entry = entry(subscriptionId);
        entry.tags.clear();
        entry.tags.putAll(tags);
        save(subscriptionId, entry);
    }

    /** Predefines a tag name; false when it is already predefined, in any casing. */
    public synchronized boolean addName(String subscriptionId, String name) {
        Entry entry = entry(subscriptionId);
        boolean added = entry.addName(name);
        save(subscriptionId, entry);
        return added;
    }

    /** Removes a predefined tag name and its predefined values; false when it was not predefined. */
    public synchronized boolean removeName(String subscriptionId, String name) {
        Entry entry = entry(subscriptionId);
        boolean removed = entry.spellings.remove(name.toLowerCase(Locale.ROOT)) != null;
        entry.values.remove(name.toLowerCase(Locale.ROOT));
        save(subscriptionId, entry);
        return removed;
    }

    /** Predefines a value of a tag name, predefining the name too; false when the value already was. */
    public synchronized boolean addValue(String subscriptionId, String name, String value) {
        Entry entry = entry(subscriptionId);
        entry.addName(name);
        List<String> known = entry.values.get(name.toLowerCase(Locale.ROOT));
        boolean added = !known.contains(value);
        if (added) {
            known.add(value);
        }
        save(subscriptionId, entry);
        return added;
    }

    /** Removes a predefined value of a tag name; false when it was not predefined. */
    public synchronized boolean removeValue(String subscriptionId, String name, String value) {
        Entry entry = entry(subscriptionId);
        List<String> known = entry.values.get(name.toLowerCase(Locale.ROOT));
        boolean removed = known != null && known.remove(value);
        save(subscriptionId, entry);
        return removed;
    }

    /** The predefined spelling of a tag name, or {@code name} itself when it is not predefined. */
    public synchronized String spelling(String subscriptionId, String name) {
        Entry entry = entries.get(key(subscriptionId));
        return entry == null ? name : entry.spellings.getOrDefault(name.toLowerCase(Locale.ROOT), name);
    }

    /** The predefined tag names, in the order they were predefined. */
    public synchronized List<String> names(String subscriptionId) {
        Entry entry = entries.get(key(subscriptionId));
        return entry == null ? List.of() : List.copyOf(entry.spellings.values());
    }

    /** The predefined values of a tag name, in the order they were predefined. */
    public synchronized List<String> values(String subscriptionId, String name) {
        Entry entry = entries.get(key(subscriptionId));
        return entry == null ? List.of()
            : List.copyOf(entry.values.getOrDefault(name.toLowerCase(Locale.ROOT), List.of()));
    }

    @Override
    public synchronized void clear() {
        if (store != null) {
            for (String key : store.keys().stream().filter(k -> k.startsWith(PREFIX)).toList()) {
                store.delete(key);
            }
        }
        entries.clear();
    }

    private static String key(String subscriptionId) {
        return subscriptionId.toLowerCase(Locale.ROOT);
    }

    private Entry entry(String subscriptionId) {
        return entries.computeIfAbsent(key(subscriptionId), ignored -> new Entry());
    }

    /** Writes the entry through, or drops it, and its stored copy, once it holds nothing. */
    private void save(String subscriptionId, Entry entry) {
        String key = key(subscriptionId);
        if (entry.isEmpty()) {
            entries.remove(key);
            if (store != null) {
                store.delete(PREFIX + key);
            }
            return;
        }
        if (store == null) {
            return;
        }
        try {
            store.put(PREFIX + key, new StoredObject(PREFIX + key, MAPPER.writeValueAsBytes(entry.toRecord()),
                Map.of(), Instant.now(), UUID.randomUUID().toString()));
        } catch (JacksonException e) {
            throw new IllegalStateException("Subscription tags: cannot serialize " + key, e);
        }
    }

    private void load() {
        if (store == null) {
            return;
        }
        for (String key : store.keys().stream().filter(k -> k.startsWith(PREFIX)).toList()) {
            store.get(key).flatMap(stored -> read(key, stored))
                .ifPresent(stored -> entries.put(key.substring(PREFIX.length()), Entry.of(stored)));
        }
        LOG.debugv("Subscription tags: {0} subscription(s) loaded from the directory store", entries.size());
    }

    private static Optional<StoredTags> read(String key, StoredObject stored) {
        try {
            return Optional.of(MAPPER.readValue(stored.data(), StoredTags.class));
        } catch (JacksonException e) {
            LOG.warnv(e, "Subscription tags: skipping unreadable entry {0}", key);
            return Optional.empty();
        }
    }

    /** One subscription's tags and predefined names; names compare case-insensitively, keeping their spelling. */
    private static final class Entry {
        private final Map<String, String> tags = new LinkedHashMap<>();
        private final Map<String, String> spellings = new LinkedHashMap<>();
        private final Map<String, List<String>> values = new LinkedHashMap<>();

        boolean addName(String name) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (spellings.containsKey(lower)) {
                return false;
            }
            spellings.put(lower, name);
            values.put(lower, new ArrayList<>());
            return true;
        }

        boolean isEmpty() {
            return tags.isEmpty() && spellings.isEmpty();
        }

        StoredTags toRecord() {
            List<StoredName> names = new ArrayList<>();
            spellings.forEach((lower, name) -> names.add(new StoredName(name, List.copyOf(values.get(lower)))));
            return new StoredTags(new LinkedHashMap<>(tags), names);
        }

        static Entry of(StoredTags stored) {
            Entry entry = new Entry();
            if (stored.tags() != null) {
                entry.tags.putAll(stored.tags());
            }
            if (stored.predefined() != null) {
                for (StoredName name : stored.predefined()) {
                    entry.addName(name.name());
                    if (name.values() != null) {
                        entry.values.get(name.name().toLowerCase(Locale.ROOT)).addAll(name.values());
                    }
                }
            }
            return entry;
        }
    }

    /** The stored form of one subscription's entry. */
    @RegisterForReflection
    record StoredTags(Map<String, String> tags, List<StoredName> predefined) {
    }

    /** A predefined tag name, as spelled when predefined, and its predefined values. */
    @RegisterForReflection
    record StoredName(String name, List<String> values) {
    }
}
