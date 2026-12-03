package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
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

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("IoT Hub routing: the router")
class IotHubRouterTest {

    private static final IotHubRef HUB = new IotHubRef("AzureCloud", "hub1", 7);
    private static final Map<String, Object> COSMOS = Map.of("name", "store", "endpointUri",
            "https://acct.documents.azure.com:443/", "databaseName", "db", "containerName", "c");
    private static final Map<String, Object> QUEUE = Map.of("name", "alerts");

    /** Records each delivery as {@code type:endpoint:device}; told to, it refuses instead. */
    private static final class Recording implements IotHubRouteDestination {
        private final String type;
        private final List<String> delivered;
        private boolean refuse;

        Recording(String type, List<String> delivered) {
            this.type = type;
            this.delivered = delivered;
        }

        @Override
        public String endpointType() {
            return type;
        }

        @Override
        public void deliver(Map<String, Object> endpoint, IotHubTelemetry telemetry) {
            if (refuse) {
                throw new IllegalStateException("refused by the test");
            }
            delivered.add(type + ":" + endpoint.get("name") + ":" + telemetry.deviceId());
        }
    }

    private final List<String> delivered = new ArrayList<>();
    private final Recording events = new Recording(RoutingRules.EVENTS_ENDPOINT, delivered);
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
        return new IotHubTelemetry(HUB, device, "{\"t\": 40}".getBytes(StandardCharsets.UTF_8),
                Map.of("ct", "application/json", "ce", "utf-8"), properties, Instant.now());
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
        router.accept(new IotHubTelemetry(again, "d3", new byte[0], Map.of(), Map.of(), Instant.now()));
        assertEquals(1, router.compiledHubs(), "a hub created again under the name replaces the old entry");
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d2", "events:events:d3"), delivered);
    }

    @Test
    void routesReadTheDevicesGenerationId() throws Exception {
        IotHubRouter withDevices = new IotHubRouter(ref -> Optional.ofNullable(hubs.get(ref)),
                (hub, device) -> "d1".equals(device) ? Optional.of("g-1") : Optional.empty(), List.of(events, cosmos));
        routing(1, List.of(route("gen", "$connectionDeviceGenerationId = 'g-1'", "store", true)), fallback(true));
        withDevices.accept(telemetry("d1", Map.of()));
        withDevices.accept(telemetry("d2", Map.of()));
        assertEquals(List.of("cosmosDBSqlContainers:store:d1", "events:events:d2"), delivered);
    }
}
