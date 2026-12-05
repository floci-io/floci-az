package io.floci.az.compat;

import com.azure.cosmos.ChangeFeedProcessor;
import com.azure.cosmos.ChangeFeedProcessorBuilder;
import com.azure.cosmos.CosmosAsyncClient;
import com.azure.cosmos.CosmosAsyncContainer;
import com.azure.cosmos.CosmosAsyncDatabase;
import com.azure.cosmos.models.ChangeFeedProcessorItem;
import com.azure.cosmos.models.ChangeFeedProcessorOptions;
import com.azure.cosmos.models.CosmosChangeFeedRequestOptions;
import com.azure.cosmos.models.FeedRange;
import com.azure.cosmos.models.FeedResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Cosmos DB change feed through the Java SDK, latest-version mode: the pull model
 * ({@code queryChangeFeed}) from the beginning, from now and from a continuation, and the change feed processor with
 * a lease container, through both {@code handleChanges} (partition-key-range leases) and
 * {@code handleLatestVersionChanges} (feed-range leases). The processor case follows the report in #727.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Cosmos DB change feed")
class CosmosChangeFeedCompatibilityTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    private CosmosAsyncClient client;
    private CosmosAsyncDatabase database;

    @BeforeAll
    void setup() {
        EmulatorConfig.assumeEmulatorRunning();
        client = EmulatorConfig.buildCosmosAsyncClient();
        String dbId = "cfdb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        client.createDatabaseIfNotExists(dbId).block();
        database = client.getDatabase(dbId);
    }

    @AfterAll
    void teardown() {
        if (database != null) {
            database.delete().onErrorResume(e -> Mono.empty()).block();
        }
        if (client != null) {
            client.close();
        }
    }

    private CosmosAsyncContainer container(String id) {
        database.createContainerIfNotExists(id, "/id").block();
        return database.getContainer(id);
    }

    private static void write(CosmosAsyncContainer container, String id, int total) {
        container.upsertItem(Map.of("id", id, "total", total)).block();
    }

    private static List<JsonNode> page(CosmosAsyncContainer container, CosmosChangeFeedRequestOptions options,
                                       List<String> continuation) {
        List<JsonNode> items = new ArrayList<>();
        for (FeedResponse<JsonNode> response : container.queryChangeFeed(options, JsonNode.class).byPage()
                .collectList().block()) {
            items.addAll(response.getResults());
            continuation.add(response.getContinuationToken());
        }
        return items;
    }

    @Test
    @DisplayName("queryChangeFeed: from the beginning, then only the writes after the continuation")
    void pullModelFromTheBeginningAndAContinuation() {
        CosmosAsyncContainer orders = container("pull-orders");
        write(orders, "o-1", 1);
        write(orders, "o-2", 2);

        List<String> tokens = new ArrayList<>();
        List<JsonNode> first = page(orders,
            CosmosChangeFeedRequestOptions.createForProcessingFromBeginning(FeedRange.forFullRange()), tokens);
        assertEquals(List.of("o-1", "o-2"), first.stream().map(n -> n.get("id").asText()).toList());

        write(orders, "o-1", 10);
        write(orders, "o-3", 3);
        String continuation = tokens.getLast();
        List<JsonNode> next = page(orders,
            CosmosChangeFeedRequestOptions.createForProcessingFromContinuation(continuation), new ArrayList<>());
        assertEquals(List.of("o-1", "o-3"), next.stream().map(n -> n.get("id").asText()).toList());
        assertEquals(10, next.getFirst().get("total").asInt());
    }

    @Test
    @DisplayName("queryChangeFeed: from now returns nothing until a later write")
    void pullModelFromNow() {
        CosmosAsyncContainer orders = container("now-orders");
        write(orders, "o-1", 1);

        List<String> tokens = new ArrayList<>();
        List<JsonNode> none = page(orders,
            CosmosChangeFeedRequestOptions.createForProcessingFromNow(FeedRange.forFullRange()), tokens);
        assertTrue(none.isEmpty(), "from now should skip the existing item: " + none);

        write(orders, "o-2", 2);
        List<JsonNode> later = page(orders,
            CosmosChangeFeedRequestOptions.createForProcessingFromContinuation(tokens.getLast()), new ArrayList<>());
        assertEquals(List.of("o-2"), later.stream().map(n -> n.get("id").asText()).toList());
    }

    @Test
    @DisplayName("ChangeFeedProcessor with handleChanges delivers an item written after it started")
    void processorWithHandleChanges() throws Exception {
        CosmosAsyncContainer orders = container("proc-orders");
        CosmosAsyncContainer leases = container("proc-leases");
        Set<String> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch received = new CountDownLatch(1);

        ChangeFeedProcessor processor = new ChangeFeedProcessorBuilder()
            .hostName("host-1")
            .feedContainer(orders)
            .leaseContainer(leases)
            .options(new ChangeFeedProcessorOptions().setStartFromBeginning(true)
                .setFeedPollDelay(Duration.ofMillis(200)))
            .handleChanges((List<JsonNode> docs) -> {
                docs.forEach(doc -> seen.add(doc.get("id").asText()));
                if (seen.contains("ORD-1")) {
                    received.countDown();
                }
            })
            .buildChangeFeedProcessor();
        processor.start().block();
        try {
            write(orders, "ORD-1", 5);
            assertTrue(received.await(WAIT.toSeconds(), TimeUnit.SECONDS), "no change within " + WAIT + ": " + seen);
        } finally {
            processor.stop().block();
        }
    }

    @Test
    @DisplayName("ChangeFeedProcessor with handleLatestVersionChanges delivers an item written after it started")
    void processorWithHandleLatestVersionChanges() throws Exception {
        CosmosAsyncContainer orders = container("lv-orders");
        CosmosAsyncContainer leases = container("lv-leases");
        Set<String> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch received = new CountDownLatch(1);

        ChangeFeedProcessor processor = new ChangeFeedProcessorBuilder()
            .hostName("host-1")
            .feedContainer(orders)
            .leaseContainer(leases)
            .options(new ChangeFeedProcessorOptions().setStartFromBeginning(true)
                .setFeedPollDelay(Duration.ofMillis(200)))
            .handleLatestVersionChanges((List<ChangeFeedProcessorItem> items) -> {
                items.forEach(item -> seen.add(item.getCurrent().get("id").asText()));
                if (seen.contains("ORD-2")) {
                    received.countDown();
                }
            })
            .buildChangeFeedProcessor();
        processor.start().block();
        try {
            write(orders, "ORD-2", 7);
            assertTrue(received.await(WAIT.toSeconds(), TimeUnit.SECONDS), "no change within " + WAIT + ": " + seen);
        } finally {
            processor.stop().block();
        }
    }
}
