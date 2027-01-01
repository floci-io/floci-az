package io.floci.az.services.apim;

import io.floci.az.core.ForwardedHeaders;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ApiManagementProxyTest {

    @Test
    void appendAddsEveryValueAfterTheBackendOnes() {
        Map<String, List<String>> headers = ForwardedHeaders.ofResponse(
                Map.of("Set-Cookie", List.of("backend=0")));

        new ApiManagementProxy.ResponseHeaderAction("set-cookie", "append", List.of("a=1", "b=2")).applyTo(headers);

        assertEquals(List.of("backend=0", "a=1", "b=2"), headers.get("Set-Cookie"));
    }
}
