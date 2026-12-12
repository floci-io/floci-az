package io.floci.az.core.auth;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.ScopeContext;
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
        when(config.services().entra().defaultTenantId()).thenReturn("default-tenant");
        return config;
    }

    private static AzureRequest request(ScopeContext scope) {
        AzureRequest request = new AzureRequest("GET", "acct", "blob", "c", null, null, Map.of(), null, false);
        return request.withScope(scope);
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
