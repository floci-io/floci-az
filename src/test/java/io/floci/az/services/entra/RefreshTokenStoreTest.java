package io.floci.az.services.entra;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.services.entra.EntraModels.RefreshToken;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RefreshTokenStoreTest {
    private final InMemoryStorage<String, StoredObject> backend = new InMemoryStorage<>();
    private final StorageFactory factory = mock(StorageFactory.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

    private EntraStore store() {
        return store(Clock.systemUTC());
    }

    private EntraStore store(Clock clock) {
        when(factory.<StoredObject>create("entra")).thenReturn(backend);
        when(config.services().entra().defaultTenantId()).thenReturn("tenant");
        return new EntraStore(factory, config, clock);
    }

    private static RefreshToken grant() {
        return new RefreshToken("tenant", "tenant", "client", "user", "openid offline_access",
                false, false, Instant.now().plusSeconds(3600));
    }

    @Test
    void aGrantPersistedBeforeItCarriedAResourceStillLoads() {
        String json = "{\"tenantId\":\"tenant\",\"directoryTenantId\":\"tenant\",\"clientId\":\"client\","
                + "\"userObjectId\":\"user\",\"scope\":\"openid offline_access\",\"confidentialClient\":false,"
                + "\"spa\":false,\"expiresAt\":\"2099-01-01T00:00:00Z\"}";

        RefreshToken grant = JacksonConfig.jsonMapper().readValue(json, RefreshToken.class);

        assertEquals("client", grant.clientId());
        assertNull(grant.resource());
        assertNull(grant.resourceScp());
        assertNull(grant.lastResource());
    }

    @Test
    void aGrantsResourceSurvivesAnotherStore() {
        RefreshToken grant = new RefreshToken("tenant", "tenant", "client", "user", null, false, false,
                Instant.now().plusSeconds(3600), "https://storage.azure.com", "user_impersonation", "https://vault.azure.net");
        String token = store().issueRefreshToken(grant);

        RefreshToken loaded = store().getRefreshToken(token).orElseThrow();

        assertEquals("https://storage.azure.com", loaded.resource());
        assertEquals("user_impersonation", loaded.resourceScp());
        assertEquals("https://vault.azure.net", loaded.lastResource());
    }

    @Test
    void onlyDigestsArePersistedAndAnotherStoreCanReadTheGrant() {
        EntraStore first = store();
        RefreshToken grant = grant();
        String token = first.issueRefreshToken(grant);
        String other = first.issueRefreshToken(grant);
        assertNotEquals(token, other);
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        for (String key : backend.keys()) {
            assertFalse(key.contains(token));
            assertFalse(new String(backend.get(key).orElseThrow().data(), StandardCharsets.UTF_8).contains(token));
        }
        assertEquals(grant, store().getRefreshToken(token).orElseThrow());
    }

    @Test
    void revocationPreventsReplacementAfterAnEarlierLookup() {
        EntraStore store = store();
        String token = store.issueRefreshToken(grant());
        RefreshToken lookedUp = store.getRefreshToken(token).orElseThrow();
        store.revokeRefreshToken(token);
        assertTrue(store.getRefreshToken(token).isEmpty());
        assertTrue(store.renewRefreshToken(token, lookedUp, grant()).isEmpty());
    }

    @Test
    void resetRevokesRefreshTokensWithoutRemovingDirectoryObjects() {
        EntraStore store = store();
        GraphDirectoryStore directory = new GraphDirectoryStore(backend, "tenant");
        directory.put(GraphDirectoryStore.user("tenant", "user", "user@example.test", "User", null));
        String token = store.issueRefreshToken(grant());
        store.clear();
        assertTrue(store.getRefreshToken(token).isEmpty());
        assertTrue(directory.get("tenant", DirectoryEntitySet.USERS, "user").isPresent());
    }

    @Test
    void issuanceRemovesExpiredRecordsAndKeepsUnexpiredTokensAndDirectoryObjects() {
        Clock clock = mock(Clock.class);
        Instant now = Instant.now();
        when(clock.instant()).thenReturn(now);
        EntraStore store = store(clock);
        GraphDirectoryStore directory = new GraphDirectoryStore(backend, "tenant");
        directory.put(GraphDirectoryStore.user("tenant", "user", "user@example.test", "User", null));
        String expiring = store.issueRefreshToken(new RefreshToken("tenant", "tenant", "client", "user",
                "openid offline_access", false, false, now.plusSeconds(60)));
        String valid = store.issueRefreshToken(grant());
        when(clock.instant()).thenReturn(now.plusSeconds(59));
        store.issueRefreshToken(grant());
        assertTrue(store.getRefreshToken(expiring).isPresent());

        when(clock.instant()).thenReturn(now.plusSeconds(60));
        store.issueRefreshToken(grant());
        assertTrue(store.getRefreshToken(expiring).isEmpty());
        assertTrue(store.getRefreshToken(valid).isPresent());
        assertTrue(directory.get("tenant", DirectoryEntitySet.USERS, "user").isPresent());
    }

    @Test
    void theFirstIssuanceAfterRestartRemovesPreviouslyExpiredRecords() {
        EntraStore original = store();
        String expired = original.issueRefreshToken(new RefreshToken("tenant", "tenant", "client", "user",
                "openid offline_access", false, false, Instant.now().minusSeconds(1)));
        String valid = original.issueRefreshToken(grant());
        EntraStore restarted = store();
        restarted.issueRefreshToken(grant());
        assertTrue(restarted.getRefreshToken(expired).isEmpty());
        assertTrue(restarted.getRefreshToken(valid).isPresent());
    }
}
