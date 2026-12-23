package io.floci.az.services.search;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The sign-in authority of the search {@code 401} challenge, for each way a request can reach the service. */
class SearchAuthChallengeTest {

    private static final String SUFFIX = "/default-tenant/oauth2/authorize\" resource=\"https://search.azure.com\"";

    private static EmulatorConfig config(String baseUrl) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn(baseUrl);
        when(config.baseUrlHttps()).thenReturn(baseUrl.replaceFirst("^http://", "https://"));
        when(config.services().entra().defaultTenantId()).thenReturn("default-tenant");
        return config;
    }

    private static AzureRequest request(String authority, boolean secure, String forwardedProto) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("X-Forwarded-Proto")).thenReturn(forwardedProto);
        return new AzureRequest("GET", "svc", "search", "indexes", headers, null, Map.of(), Map.of(), null, secure,
                null, null, "indexes", null, authority);
    }

    /** A request the routing filter took by path, {@code /svc-search/...}: it marks those with the account suffix. */
    private static AzureRequest pathStyleRequest(String authority, boolean secure) {
        AzureRequest request = request(authority, secure, null);
        when(request.headers().getHeaderString("x-floci-account-suffix")).thenReturn("-search");
        return request;
    }

    private static String challenge(String baseUrl, AzureRequest request) {
        return new SearchAuth(config(baseUrl)).challenge(request);
    }

    @Test
    void aPathStyleRequestSignsInAtTheAuthorityItReached() {
        assertEquals("Bearer authorization=\"https://floci.local:8443" + SUFFIX,
                challenge("http://localhost:4577", pathStyleRequest("floci.local:8443", true)));
    }

    @Test
    void aPathStyleRequestOnAHostNamedAfterTheServiceSignsInAtThatHost() {
        assertEquals("Bearer authorization=\"https://svc.proxy.example" + SUFFIX,
                challenge("http://localhost:4577", pathStyleRequest("svc.proxy.example", true)));
    }

    @Test
    void aHostStyleRequestOverHttpSignsInAtTheEmulatorOverHttp() {
        assertEquals("Bearer authorization=\"http://localhost:4577" + SUFFIX,
                challenge("http://localhost:4577", request("svc.search.windows.net", false, null)));
    }

    @Test
    void aHostStyleRequestOverHttpsSignsInAtTheEmulatorOverHttps() {
        assertEquals("Bearer authorization=\"https://localhost:4577" + SUFFIX,
                challenge("http://localhost:4577", request("SVC.search.windows.net", true, null)));
    }

    @Test
    void aHostStyleRequestForwardedAsHttpsSignsInOverHttps() {
        assertEquals("Bearer authorization=\"https://localhost:4577" + SUFFIX,
                challenge("http://localhost:4577", request("svc.search.windows.net", false, "https")));
    }

    @Test
    void aHostStyleRequestOverHttpKeepsAnHttpsBaseUrl() {
        assertEquals("Bearer authorization=\"https://floci.example" + SUFFIX,
                challenge("https://floci.example", request("svc.search.windows.net", false, null)));
    }

    @Test
    void aRequestWithNoAuthorityUsesTheConfiguredBaseUrl() {
        assertEquals("Bearer authorization=\"http://localhost:4577" + SUFFIX,
                challenge("http://localhost:4577", request(null, false, null)));
    }
}
