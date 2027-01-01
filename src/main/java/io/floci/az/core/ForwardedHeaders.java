package io.floci.az.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The headers a proxy of floci-az passes on. */
public final class ForwardedHeaders {

    private static final Set<String> NOT_FORWARDED = Set.of("connection", "content-length", "keep-alive",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");

    private ForwardedHeaders() {
    }

    /**
     * A backend's response headers that a proxy passes on to its caller, keyed case-insensitively. The hop-by-hop
     * and framing headers are left for the proxy's own connection to set, and so is every header the backend's
     * {@code Connection} header names (RFC 9110 section 7.6.1), since those belong to that connection alone.
     */
    public static Map<String, List<String>> ofResponse(Map<String, List<String>> backendHeaders) {
        Set<String> dropped = new HashSet<>(NOT_FORWARDED);
        backendHeaders.forEach((name, values) -> {
            if ("connection".equalsIgnoreCase(name)) {
                for (String value : values) {
                    for (String token : value.split(",")) {
                        if (!token.isBlank()) {
                            dropped.add(token.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        });
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        backendHeaders.forEach((name, values) -> {
            if (!name.startsWith(":") && !dropped.contains(name.toLowerCase(Locale.ROOT))) {
                headers.computeIfAbsent(name, k -> new ArrayList<>()).addAll(values);
            }
        });
        return headers;
    }
}
