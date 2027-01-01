package io.floci.az.core;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ForwardedHeadersTest {

    @Test
    void headersTheBackendConnectionNamesAreNotForwarded() {
        Map<String, List<String>> backend = new LinkedHashMap<>();
        backend.put("Connection", List.of("keep-alive, X-Backend-Hop"));
        backend.put("X-Backend-Hop", List.of("hop"));
        backend.put("Transfer-Encoding", List.of("chunked"));
        backend.put("X-Kept", List.of("kept"));
        backend.put(":status", List.of("200"));

        Map<String, List<String>> forwarded = ForwardedHeaders.ofResponse(backend);

        assertEquals(Map.of("X-Kept", List.of("kept")), Map.copyOf(forwarded));
        assertTrue(forwarded.containsKey("x-kept"), "the forwarded headers are keyed case-insensitively");
    }
}
