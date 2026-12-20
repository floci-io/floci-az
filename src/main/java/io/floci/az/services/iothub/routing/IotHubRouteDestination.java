package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.IotHubModels;
import io.floci.az.services.iothub.IotHubTelemetry;

import java.util.List;
import java.util.Map;

/**
 * Where the router delivers a message routed to an endpoint: one bean per endpoint type, which may serve several
 * ({@link #endpointTypes()}). A type with no bean has its messages dropped, as the built-in {@code events} endpoint's
 * are until it is served.
 */
public interface IotHubRouteDestination {

    /**
     * The endpoint types it serves: {@link IotHubModels#EVENTS_ENDPOINT}, or some of
     * {@link RoutingRules#ENDPOINT_TYPES}.
     */
    List<String> endpointTypes();

    /**
     * Delivers {@code telemetry} to {@code endpoint}, the stored endpoint object (for {@code events}, just its name)
     * of the type {@code endpointType}. {@code message} is the message as the routes saw it, shared by every endpoint
     * it goes to, so what it parses is parsed once; it is not thread-safe, and is used on the calling thread only.
     * Throws to have the message offered again: every endpoint it was routed to then gets it again, those it was
     * delivered to included.
     */
    void deliver(String endpointType, Map<String, Object> endpoint, IotHubTelemetry telemetry, RoutingMessage message)
            throws Exception;

    /** Forgets what it keeps about the hub {@code hubName}: called when the hub is deleted or its routing changes. */
    default void forget(String hubName) {
    }

    /** Forgets what it keeps about every hub: {@code POST /_floci/state/reset}. */
    default void forgetAll() {
    }
}
