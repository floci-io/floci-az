package io.floci.az.services.iothub;

import jakarta.ws.rs.core.Response;

/**
 * A request refused part way, carrying the answer to send. Thrown from inside a store change it also aborts the
 * change. It records no stack trace, as it is an answer rather than a fault.
 */
final class IotHubRefusal extends RuntimeException {

    private final transient Response response;

    IotHubRefusal(Response response) {
        super(null, null, false, false);
        this.response = response;
    }

    Response response() {
        return response;
    }
}
