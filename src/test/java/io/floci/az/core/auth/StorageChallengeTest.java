package io.floci.az.core.auth;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.ScopeContext;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageChallengeTest {

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4577");
        when(config.baseUrlHttps()).thenReturn("https://localhost:4577");
        when(config.services().entra().defaultTenantId()).thenReturn("default-tenant");
        return config;
    }

    private static AzureRequest request(ScopeContext scope) {
        AzureRequest request = new AzureRequest("GET", "acct", "blob", "c", null, null, Map.of(), null, false);
        return request.withScope(scope);
    }

    private static AzureRequest hostStyle(boolean secure, String forwardedProto) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("X-Forwarded-Proto")).thenReturn(forwardedProto);
        return new AzureRequest("GET", "acct", "blob", "c", headers, null, Map.of(), Map.of(), null, secure,
                null, null, "c", null, "acct.blob.core.windows.net").withHostAddressed(true);
    }

    @Test
    void aHostStyleRequestOverHttpSignsInOverHttp() {
        assertEquals("Bearer authorization_uri=http://localhost:4577/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(hostStyle(false, null), config()));
    }

    @Test
    void aHostStyleRequestOverHttpsKeepsHttpsForTheEmulatorsOwnAuthority() {
        assertEquals("Bearer authorization_uri=https://localhost:4577/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(hostStyle(true, null), config()));
    }

    @Test
    void aHostStyleRequestForwardedAsHttpsKeepsHttps() {
        assertEquals("Bearer authorization_uri=https://localhost:4577/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(hostStyle(false, "https"), config()));
    }

    @Test
    void aHostStyleRequestOverHttpKeepsAnHttpsBaseUrl() {
        EmulatorConfig config = config();
        when(config.effectiveBaseUrl()).thenReturn("https://floci.example");
        when(config.baseUrlHttps()).thenReturn("https://floci.example");

        assertEquals("Bearer authorization_uri=https://floci.example/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(hostStyle(false, null), config));
    }

    @Test
    void aPathStyleRequestOnAHostStartingWithTheAccountKeepsThatHost() {
        AzureRequest request = new AzureRequest("GET", "acct", "blob", "c", null, null, Map.of(), Map.of(), null, true,
                null, null, "acct/c", null, "acct.proxy.example");

        assertEquals("Bearer authorization_uri=https://acct.proxy.example/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(request, config()));
    }

    @Test
    void valueIsLearnsFormWithTheEmulatorAsAuthority() {
        assertEquals("Bearer authorization_uri=http://localhost:4577/t-1/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.value("http://localhost:4577", "t-1"));
    }

    @Test
    void theTenantOfTheRequestScopeNamesTheAuthorizationPath() {
        ScopeContext scope = new ScopeContext(null, "request-tenant", null, null, null, null);

        assertEquals("Bearer authorization_uri=http://localhost:4577/request-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(request(scope), config()));
    }

    @Test
    void aRequestWithoutAScopeUsesTheDefaultTenant() {
        assertEquals("Bearer authorization_uri=http://localhost:4577/default-tenant/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.header(request(null), config()));
    }
}
