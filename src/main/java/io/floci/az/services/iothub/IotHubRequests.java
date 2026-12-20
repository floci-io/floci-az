package io.floci.az.services.iothub;

import io.floci.az.core.AzureRequest;

/** Request headers, read alike by the ARM API and the service API on the hub host names. */
final class IotHubRequests {

    private IotHubRequests() {}

    /** The header {@code name}, or null when it is absent. */
    static String header(AzureRequest req, String name) {
        return req.headers() == null ? null : req.headers().getHeaderString(name);
    }

    /**
     * {@code If-Match}'s ETag without its quotes or weak marker, {@code *} for the wildcard, or null when the header
     * is absent or blank.
     */
    static String ifMatch(AzureRequest req) {
        String header = header(req, "If-Match");
        if (header == null || header.isBlank()) {
            return null;
        }
        String etag = header.trim();
        if (etag.startsWith("W/")) {
            etag = etag.substring(2);
        }
        if (etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"")) {
            etag = etag.substring(1, etag.length() - 1);
        }
        return etag;
    }
}
