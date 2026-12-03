package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.mqtt.IotHubTelemetry;

import java.util.Map;

/**
 * Where the router delivers a message routed to an endpoint of one type: one bean per type of {@link #endpointType()}.
 * A type with no bean has its messages dropped, as the built-in {@code events} endpoint's and the Cosmos DB
 * endpoints' are until they are served.
 */
public interface IotHubRouteDestination {

    /** {@link RoutingRules#EVENTS_ENDPOINT}, or one of {@link RoutingRules#ENDPOINT_TYPES}. */
    String endpointType();

    /**
     * Delivers {@code telemetry} to {@code endpoint}, the stored endpoint object (for {@code events}, just its name).
     * Throws to have the message offered again; the endpoints it was already delivered to then get it twice.
     */
    void deliver(Map<String, Object> endpoint, IotHubTelemetry telemetry) throws Exception;
}
