package io.floci.az.services.iothub.routing;

import io.floci.az.core.arm.ArmJson;
import io.floci.az.services.iothub.IotHubArmService;
import io.floci.az.services.iothub.mqtt.IotHubIngress;
import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

/**
 * Message routing: the ingress of every hub's telemetry. Each enabled {@code DeviceMessages} route whose condition
 * holds sends the message to its endpoint; the fallback route, when it is enabled, takes a message no route took.
 * Several routes to one endpoint deliver the message there once. Each endpoint's delivery is its type's
 * {@link IotHubRouteDestination}; a type without one drops the message, which is logged at DEBUG. A delivery that
 * throws does not keep the message from the other endpoints: each is tried, and the first failure is then thrown, so
 * the message is offered again.
 *
 * <p>A hub's routes are compiled once per version of the hub, so a PUT that changes them applies to the next message,
 * and the destinations forget what they kept about the hub's old routes. Deleting a hub, or resetting floci-az,
 * forgets its compiled routes.
 */
@ApplicationScoped
public class IotHubRouter implements IotHubIngress {

    private static final Logger LOG = Logger.getLogger(IotHubRouter.class);

    private static final String DEVICE_MESSAGES = "DeviceMessages";

    private final Function<IotHubRef, Optional<StoredRouting>> lookup;
    private final Map<String, IotHubRouteDestination> destinations = new HashMap<>();
    /** Each hub's compiled routes, by hub name: one entry per hub, whatever its incarnations and versions. */
    private final Map<String, Compiled> compiled = new ConcurrentHashMap<>();
    /**
     * Held for reading while a message is routed and delivered, and for writing by {@link #forgetAll()}: a reset waits
     * for the deliveries under way, so none writes into a destination a test recreates once the reset has returned.
     * A delivery reads the hub store, so the write lock must not be taken while holding the store's lock.
     */
    private final ReadWriteLock deliveries = new ReentrantReadWriteLock();

    @Inject
    public IotHubRouter(IotHubArmService arm, @Any Instance<IotHubRouteDestination> destinations) {
        this(arm::routing, destinations);
    }

    /** A router over {@code lookup}'s routing, for tests that give it their own destinations. */
    protected IotHubRouter(Function<IotHubRef, Optional<StoredRouting>> lookup,
                           Iterable<IotHubRouteDestination> destinations) {
        this.lookup = lookup;
        if (destinations != null) {
            destinations.forEach(destination -> destination.endpointTypes()
                    .forEach(type -> this.destinations.put(type, destination)));
        }
    }

    /** A hub's stored {@code properties.routing}, and the version of the hub it was read from. */
    public record StoredRouting(long version, Map<String, Object> routing) {
    }

    @Override
    public void accept(IotHubTelemetry telemetry) throws Exception {
        Lock delivering = deliveries.readLock();
        delivering.lock();
        try {
            route(telemetry);
        } finally {
            delivering.unlock();
        }
    }

    private void route(IotHubTelemetry telemetry) throws Exception {
        IotHubRef hub = telemetry.hub();
        Optional<StoredRouting> stored = lookup.apply(hub);
        if (stored.isEmpty()) {
            compiled.computeIfPresent(hub.name(), (name, had) -> had.hub().equals(hub) ? null : had);
            LOG.debugv("IoT hub {0}: dropped a message from device {1}; the hub is gone", hub.name(),
                    telemetry.deviceId());
            return;
        }
        Compiled had = compiled.get(hub.name());
        Compiled routes;
        if (had != null && had.hub().equals(hub) && had.version() == stored.get().version()) {
            routes = had;
        } else {
            // Compiled outside the map's lock: two senders may both compile one version, which is harmless, and the
            // newer of two versions of one incarnation stays, whichever is put last.
            routes = compile(hub, stored.get());
            compiled.merge(hub.name(), routes, IotHubRouter::newer);
            if (had != null) {
                forgetDestinations(hub.name());
            }
        }
        RoutingMessage message = RoutingMessage.of(telemetry);
        Set<String> matched = new LinkedHashSet<>();
        for (Route route : routes.routes()) {
            if (route.condition().matches(message)) {
                matched.add(route.endpoint().toLowerCase(Locale.ROOT));
            }
        }
        if (matched.isEmpty() && routes.fallback() != null && routes.fallback().condition().matches(message)) {
            matched.add(routes.fallback().endpoint().toLowerCase(Locale.ROOT));
        }
        Exception failure = null;
        for (String endpointName : matched) {
            try {
                deliver(hub, routes.endpoints().get(endpointName), endpointName, telemetry, message);
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                } else if (e != failure) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Which of two compiled routes of one hub name to keep. Of two incarnations, the one just compiled: the lookup
     * has just found it live, and incarnation numbers are random, so their order says nothing. A message of a deleted
     * incarnation that compiles after the new one costs the new one a recompile at its next message, no more.
     */
    private static Compiled newer(Compiled had, Compiled fresh) {
        if (had.hub().incarnation() != fresh.hub().incarnation()) {
            return fresh;
        }
        return had.version() > fresh.version() ? had : fresh;
    }

    /**
     * Forgets the compiled routes of the hub {@code hubName}, its endpoints' credentials included: called when the hub
     * is deleted, as it may get no more traffic to show it is gone.
     */
    public void forget(String hubName) {
        compiled.remove(hubName);
        forgetDestinations(hubName);
    }

    private void forgetDestinations(String hubName) {
        destinations.values().stream().distinct().forEach(destination -> destination.forget(hubName));
    }

    /**
     * Forgets every hub's compiled routes, and what the destinations keep: {@code POST /_floci/state/reset}. Waits for
     * the deliveries under way; call it after the hubs are gone and without holding the hub store's lock.
     */
    public void forgetAll() {
        Lock resetting = deliveries.writeLock();
        resetting.lock();
        try {
            compiled.clear();
            destinations.values().stream().distinct().forEach(IotHubRouteDestination::forgetAll);
        } finally {
            resetting.unlock();
        }
    }

    /** How many hubs' routes are compiled; for tests. */
    int compiledHubs() {
        return compiled.size();
    }

    private void deliver(IotHubRef hub, Endpoint endpoint, String name, IotHubTelemetry telemetry,
                         RoutingMessage message) throws Exception {
        IotHubRouteDestination destination = endpoint == null ? null : destinations.get(endpoint.type());
        if (destination == null) {
            LOG.debugv("IoT hub {0}: took a {1}-byte message from device {2} for endpoint {3}; no destination"
                    + " delivers there", hub.name(), telemetry.body().length, telemetry.deviceId(), name);
            return;
        }
        destination.deliver(endpoint.type(), endpoint.properties(), telemetry, message);
    }

    // ── Compiling ────────────────────────────────────────────────────────────

    private record Route(String name, RouteCondition condition, String endpoint) {
    }

    private record Endpoint(String type, Map<String, Object> properties) {
    }

    /** A hub's enabled device-message routes, its fallback route (null when disabled) and its endpoints by name. */
    private record Compiled(IotHubRef hub, long version, List<Route> routes, Route fallback,
                            Map<String, Endpoint> endpoints) {
    }

    private static Compiled compile(IotHubRef hub, StoredRouting stored) {
        Map<String, Object> routing = stored.routing();
        List<Route> routes = new ArrayList<>();
        if (routing.get("routes") instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> route) {
                    compileRoute(hub, ArmJson.cast(route)).ifPresent(routes::add);
                }
            }
        }
        Route fallback = routing.get("fallbackRoute") instanceof Map<?, ?> route
                ? compileRoute(hub, ArmJson.cast(route)).orElse(null) : null;
        Map<String, Endpoint> endpoints = new HashMap<>();
        endpoints.put(RoutingRules.EVENTS_ENDPOINT, new Endpoint(RoutingRules.EVENTS_ENDPOINT,
                Map.of("name", RoutingRules.EVENTS_ENDPOINT)));
        Map<String, Object> custom = ArmJson.cast(routing.get("endpoints"));
        for (String type : RoutingRules.ENDPOINT_TYPES) {
            if (custom.get(type) instanceof List<?> list) {
                for (Object entry : list) {
                    if (entry instanceof Map<?, ?> endpoint && endpoint.get("name") instanceof String name) {
                        endpoints.putIfAbsent(name.toLowerCase(Locale.ROOT),
                                new Endpoint(type, ArmJson.cast(endpoint)));
                    }
                }
            }
        }
        return new Compiled(hub, stored.version(), List.copyOf(routes), fallback, Map.copyOf(endpoints));
    }

    /** The route when it is enabled, reads device messages and its condition parses. */
    private static Optional<Route> compileRoute(IotHubRef hub, Map<String, Object> route) {
        String name = ArmJson.string(route, "name", "$fallback");
        if (!Boolean.TRUE.equals(route.get("isEnabled"))
                || !(route.get("source") instanceof String source) || !DEVICE_MESSAGES.equalsIgnoreCase(source)
                || !(route.get("endpointNames") instanceof List<?> names) || names.isEmpty()
                || !(names.getFirst() instanceof String endpoint)) {
            return Optional.empty();
        }
        try {
            String condition = route.get("condition") instanceof String text ? text : null;
            return Optional.of(new Route(name, RouteCondition.parse(condition), endpoint));
        } catch (RouteCondition.InvalidCondition e) {
            LOG.warnv("IoT hub {0}: route {1} matches no message: {2}", hub.name(), name, e.getMessage());
            return Optional.empty();
        }
    }
}
