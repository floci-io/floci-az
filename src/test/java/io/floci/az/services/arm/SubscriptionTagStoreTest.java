package io.floci.az.services.arm;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("SubscriptionTagStore: subscription tags and predefined tag names survive a restart")
class SubscriptionTagStoreTest {

    private static final String SUB = "7a1d0000-0000-4000-8000-00000000c0a7";

    @Test
    void subscriptionTagsAreReadBackInOrderAndInAnyCasingAfterARestart() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "probe");
        tags.put("Env", "dev");
        new SubscriptionTagStore(store).setTags(SUB, tags);

        SubscriptionTagStore restarted = new SubscriptionTagStore(store);

        assertEquals(tags, restarted.tags(SUB));
        assertEquals(List.of("owner", "Env"), List.copyOf(restarted.tags(SUB.toUpperCase()).keySet()));
    }

    @Test
    void predefinedNamesKeepTheirSpellingAndValuesAfterARestart() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        SubscriptionTagStore running = new SubscriptionTagStore(store);
        running.addName(SUB, "CostCenter");
        running.addValue(SUB, "costcenter", "1234");
        running.addValue(SUB, "Team", "blue");

        SubscriptionTagStore restarted = new SubscriptionTagStore(store);

        assertEquals(List.of("CostCenter", "Team"), restarted.names(SUB));
        assertEquals("CostCenter", restarted.spelling(SUB, "COSTCENTER"));
        assertEquals(List.of("1234"), restarted.values(SUB, "costCenter"));
        assertEquals(List.of("blue"), restarted.values(SUB, "team"));
        assertFalse(restarted.addName(SUB, "costcenter"), "a reloaded name is still predefined");
    }

    @Test
    void aSubscriptionLeftWithNothingHasNoStoredEntry() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        SubscriptionTagStore running = new SubscriptionTagStore(store);
        running.setTags(SUB, Map.of("owner", "probe"));
        running.addValue(SUB, "Env", "dev");

        running.setTags(SUB, Map.of());
        assertTrue(running.removeValue(SUB, "env", "dev"));
        assertTrue(running.removeName(SUB, "ENV"));

        assertEquals(List.of(), store.keys().stream().filter(k -> k.startsWith("subscriptiontags/")).toList());
        SubscriptionTagStore restarted = new SubscriptionTagStore(store);
        assertEquals(Map.of(), restarted.tags(SUB));
        assertEquals(List.of(), restarted.names(SUB));
    }

    @Test
    void removingWhatWasNeverPredefinedReportsSoAndStoresNothing() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        SubscriptionTagStore running = new SubscriptionTagStore(store);

        assertFalse(running.removeName(SUB, "absent"));
        assertFalse(running.removeValue(SUB, "absent", "v"));

        assertTrue(store.keys().isEmpty());
    }

    @Test
    void clearDropsTheStoredEntriesAndLeavesOtherDirectoryEntries() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        store.put("subscription/" + SUB, new StoredObject("subscription/" + SUB,
            "{}".getBytes(StandardCharsets.UTF_8), Map.of(), Instant.now(), "etag"));
        SubscriptionTagStore running = new SubscriptionTagStore(store);
        running.setTags(SUB, Map.of("owner", "probe"));
        running.addName(SUB, "Env");

        running.clear();

        assertEquals(List.of("subscription/" + SUB), List.copyOf(store.keys()));
        assertEquals(Map.of(), new SubscriptionTagStore(store).tags(SUB));
    }

    @Test
    void anUnreadableEntryIsSkippedRatherThanFailingTheStart() {
        StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
        store.put("subscriptiontags/" + SUB, new StoredObject("subscriptiontags/" + SUB,
            "not json".getBytes(StandardCharsets.UTF_8), Map.of(), Instant.now(), "etag"));

        SubscriptionTagStore restarted = new SubscriptionTagStore(store);

        assertEquals(Map.of(), restarted.tags(SUB));
    }
}
