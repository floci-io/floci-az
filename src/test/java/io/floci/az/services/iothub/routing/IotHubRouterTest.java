package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.IotHubModels;
import io.floci.az.services.iothub.IotHubRef;
import io.floci.az.services.iothub.IotHubTelemetry;
import io.floci.az.services.iothub.routing.IotHubRouter.StoredRouting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("IoT Hub routing: the router")
class IotHubRouterTest {

    private static final IotHubRef HUB = new IotHubRef("AzureCloud", "hub1", 7);
    private static final Map<String, Object> COSMOS = Map.of("name", "store", "endpointUri",
            "https://acct.documents.azure.com:443/", "databaseName", "db", "containerName", "c");
    private static final Map<String, Object> QUEUE = Map.of("name", "alerts");

    /**
     * Records each delivery as {@code type:endpoint:device}, and the type the router named; told to, it refuses
     * instead. What it is told to forget goes to {@link #forgotten}.
     */
    private static class Recording implements IotHubRouteDestination {
        private final String type;
        private final List<String> delivered;
        private final List<String> forgotten = new ArrayList<>();
        private final List<RoutingMessage> messages = new ArrayList<>();
        private boolean refuse;

        Recording(String type, List<String> delivered) {
            this.type = type;
            this.delivered = delivered;
        }

        @Override
        public List<String> endpointTypes() {
            return List.of(type);
        }

        @Override
        public void forget(String hubName) {
            forgotten.add("forget:" + hubName);
        }

        @Override
        public void forgetAll() {
            forgotten.add("forgetAll");
        }

        @Override
        public void deliver(String endpointType, Map<String, Object> endpoint, IotHubTelemetry telemetry,
                            RoutingMessage message) {
            assertTrue(endpointTypes().contains(endpointType), "the router names the endpoint's type");
            messages.add(message);
            if (refuse) {
                throw new IllegalStateException("refused by the test");
            }
            delivered.add(type + ":" + endpoint.get("name") + ":" + telemetry.deviceId());
        }
    }

    private final List<String> delivered = new ArrayList<>();
    private final Recording events = new Recording(IotHubModels.EVENTS_ENDPOINT, delivered);
    private final Recording cosmos = new Recording("cosmosDBSqlContainers", delivered);
    private final Map<IotHubRef, StoredRouting> hubs = new HashMap<>();
    private final IotHubRouter router = new IotHubRouter(ref -> Optional.ofNullable(hubs.get(ref)),
            List.of(events, cosmos));

    private static Map<String, Object> route(String name, String condition, String endpoint, boolean enabled) {
        Map<String, Object> route = new HashMap<>();
        route.put("name", name);
        route.put("source", "DeviceMessages");
        route.put("condition", condition);
        route.put("endpointNames", List.of(endpoint));
        route.put("isEnabled", enabled);
        return route;
    }

    private static Map<String, Object> fallback(boolean enabled) {
        return route("$fallback", "true", "events", enabled);
    }

    private void routing(long version, List<Map<String, Object>> routes, Map<String, Object> fallback) {
        Map<String, Object> routing = new HashMap<>();
        routing.put("endpoints", Map.of("cosmosDBSqlContainers", List.of(COSMOS), "serviceBusQueues", List.of(QUEUE)));
        routing.put("routes", routes);
        if (fallback != null) {
            routing.put("fallbackRoute", fallback);
        }
        hubs.put(HUB, new StoredRouting(version, routing));
    }

    private static IotHubTelemetry telemetry(String device, Map<String, String> properties) {
        return new IotHubTelemetry(HUB, device, "gen-" + device, "{\"t\": 40}".getBytes(StandardCharsets.UTF_8),
                Map.of("ct", "application/json", "ce", "utf-8"), properties, Instant.now(), "m-" + device);
    }

    @Test
    void aMessageGoesToTheEndpointOfEachRouteThatMatches() throws Exception {
        routing(1, List.of(route("hot", "$body.t > 30", "store", true),
                route("lab", "room = 'lab'", "events", true)), fallback(true));
        router.accept(telemetry("d1", Map.of("room", "lab")));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d1"), delivered);
    }

    @Test
    void routesToOneEndpointDeliverThereOnce() throws Exception {
        routing(1, List.of(route("a", "true", "store", true), route("b", "$connectionDeviceId = 'd1'", "STORE",
                true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1"), delivered);
    }

    @Test
    void theFallbackRouteTakesOnlyWhatNoRouteTook() throws Exception {
        routing(1, List.of(route("cold", "$body.t < 0", "store", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of("events:events:d1"), delivered);
    }

    @Test
    void aDisabledRouteOrFallbackTakesNothing() throws Exception {
        routing(1, List.of(route("off", "true", "store", false)), fallback(false));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of(), delivered);

        routing(2, List.of(), null);
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of(), delivered, "a hub whose routing has no fallback route routes nothing");
    }

    @Test
    void aRouteForAnotherSourceDoesNotSeeDeviceMessages() throws Exception {
        Map<String, Object> twin = route("twin", "true", "store", true);
        twin.put("source", "TwinChangeEvents");
        routing(1, List.of(twin), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of("events:events:d1"), delivered);
    }

    @Test
    void anEndpointTypeWithNoDestinationDropsTheMessage() throws Exception {
        routing(1, List.of(route("q", "true", "alerts", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of(), delivered, "no Service Bus destination is served, and the fallback does not apply");
    }

    @Test
    void aChangedHubAppliesItsNewRoutesToTheNextMessage() throws Exception {
        routing(1, List.of(route("all", "true", "store", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        routing(2, List.of(), fallback(true));
        router.accept(telemetry("d2", Map.of()));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d2"), delivered);
    }

    @Test
    void aDeletedHubDropsItsMessages() throws Exception {
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of(), delivered);
    }

    @Test
    void aStoredConditionThatDoesNotParseMatchesNothing() throws Exception {
        routing(1, List.of(route("broken", "level =", "store", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of("events:events:d1"), delivered);
    }

    @Test
    void aDestinationThatFailsHasTheMessageOfferedAgain() {
        routing(1, List.of(), fallback(true));
        events.refuse = true;
        assertThrows(IllegalStateException.class, () -> router.accept(telemetry("d1", Map.of())));
    }

    @Test
    void forgettingAHubTellsEachDestinationOnce() {
        Recording both = new Recording("both", delivered) {
            @Override
            public List<String> endpointTypes() {
                return List.of("cosmosDBSqlContainers", "cosmosDBSqlCollections");
            }
        };
        IotHubRouter forgetting = new IotHubRouter(ref -> Optional.empty(), List.of(both));
        forgetting.forget("hub1");
        forgetting.forgetAll();
        assertEquals(List.of("forget:hub1", "forgetAll"), both.forgotten);
    }

    @Test
    void aFailingEndpointDoesNotKeepTheMessageFromTheOthers() {
        routing(1, List.of(route("lab", "true", "events", true), route("hot", "true", "store", true)),
                fallback(true));
        events.refuse = true;
        assertThrows(IllegalStateException.class, () -> router.accept(telemetry("d1", Map.of())));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1"), delivered,
                "the endpoint after the failing one still gets the message");
    }

    @Test
    void everyFailureIsThrownTheFirstWithTheRestSuppressed() {
        routing(1, List.of(route("lab", "true", "events", true), route("hot", "true", "store", true)),
                fallback(true));
        events.refuse = true;
        cosmos.refuse = true;
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> router.accept(telemetry("d1", Map.of())));
        assertEquals(1, thrown.getSuppressed().length);
    }

    @Test
    void theEndpointsOfOneMessageShareItsRoutingMessage() throws Exception {
        routing(1, List.of(route("lab", "true", "events", true), route("hot", "true", "store", true)),
                fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertSame(events.messages.getFirst(), cosmos.messages.getFirst());
    }

    @Test
    void aResetWaitsForTheDeliveryUnderWay() throws Exception {
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Recording slow = new Recording(IotHubModels.EVENTS_ENDPOINT, delivered) {
            @Override
            public void deliver(String endpointType, Map<String, Object> endpoint, IotHubTelemetry telemetry,
                                RoutingMessage message) {
                delivering.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.deliver(endpointType, endpoint, telemetry, message);
            }
        };
        IotHubRouter slowRouter = new IotHubRouter(ref -> Optional.ofNullable(hubs.get(ref)), List.of(slow));
        routing(1, List.of(), fallback(true));
        Thread sender = new Thread(() -> {
            try {
                slowRouter.accept(telemetry("d1", Map.of()));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        sender.start();
        assertTrue(delivering.await(10, TimeUnit.SECONDS), "the delivery did not begin");

        Thread reset = new Thread(slowRouter::forgetAll);
        reset.start();
        reset.join(300);
        assertTrue(reset.isAlive(), "the reset returned while a delivery was under way");
        release.countDown();
        reset.join(10_000);
        sender.join(10_000);
        assertFalse(reset.isAlive());
        assertEquals(List.of("events:events:d1"), delivered, "the delivery finished before the reset");
        assertEquals(List.of("forgetAll"), slow.forgotten);
    }

    @Test
    void changedRoutesHaveTheDestinationsForgetTheHub() throws Exception {
        routing(1, List.of(), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of(), cosmos.forgotten, "the first compile and a repeat forget nothing");
        routing(2, List.of(), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(List.of("forget:" + HUB.name()), cosmos.forgotten);
    }

    @Test
    void aDeletedOrResetHubsCompiledRoutesAreForgotten() throws Exception {
        routing(1, List.of(), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        assertEquals(1, router.compiledHubs());
        router.forget(HUB.name());
        assertEquals(0, router.compiledHubs(), "a deleted hub may get no more traffic, so deleting it forgets it");

        router.accept(telemetry("d1", Map.of()));
        router.forgetAll();
        assertEquals(0, router.compiledHubs());
    }

    @Test
    void aHubKeepsOneEntryAndTheNewerVersionStays() throws Exception {
        routing(2, List.of(route("all", "true", "store", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        // A sender that read the hub before its last write compiles the older version; the newer one stays.
        routing(1, List.of(), fallback(true));
        router.accept(telemetry("d2", Map.of()));
        assertEquals(1, router.compiledHubs());

        IotHubRef again = new IotHubRef(HUB.cloud(), HUB.name(), HUB.incarnation() + 1);
        hubs.put(again, new StoredRouting(1, Map.of("fallbackRoute", fallback(true))));
        router.accept(new IotHubTelemetry(again, "d3", null, new byte[0], Map.of(), Map.of(), Instant.now(), "m-d3"));
        assertEquals(1, router.compiledHubs(), "a hub created again under the name replaces the old entry");
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d2", "events:events:d3"), delivered);
    }

    @Test
    void aHubCreatedAgainKeepsItsRoutesWhateverItsIncarnationNumber() throws Exception {
        // Incarnations are random: the old hub's may be the larger number. Its routes are compiled last, as by a
        // message read just before the delete; the new hub's routes still stay after its first message.
        IotHubRef older = new IotHubRef(HUB.cloud(), HUB.name(), 1000);
        IotHubRef newer = new IotHubRef(HUB.cloud(), HUB.name(), 5);
        hubs.put(older, new StoredRouting(1, Map.of("fallbackRoute", fallback(true))));
        router.accept(new IotHubTelemetry(older, "d0", null, new byte[0], Map.of(), Map.of(), Instant.now(), "m-d0"));
        hubs.put(newer, new StoredRouting(1, Map.of("fallbackRoute", fallback(true))));
        for (int i = 1; i <= 3; i++) {
            router.accept(new IotHubTelemetry(newer, "d" + i, null, new byte[0], Map.of(), Map.of(), Instant.now(),
                    "m-d" + i));
        }
        assertEquals(List.of("forget:" + HUB.name()), cosmos.forgotten,
                "the new hub's routes are compiled once, not for every message");
    }

    @Test
    void routesReadTheGenerationOfTheDeviceThatSentTheMessage() throws Exception {
        routing(1, List.of(route("gen", "$connectionDeviceGenerationId = 'gen-d1'", "store", true)), fallback(true));
        router.accept(telemetry("d1", Map.of()));
        router.accept(telemetry("d2", Map.of()));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d2"), delivered);
    }
}
