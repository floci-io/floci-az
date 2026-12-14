package io.floci.az.services.blob;

import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BlobStoredAccessPoliciesTest {

    private static final String POLICIES = "<SignedIdentifiers><SignedIdentifier><Id>p1</Id><AccessPolicy>"
            + "<Expiry>2099-01-01T00:00:00Z</Expiry><Permission>r</Permission></AccessPolicy></SignedIdentifier>"
            + "</SignedIdentifiers>";

    private StorageBackend<String, StoredObject> store;
    private BlobStoredAccessPolicies policies;

    @BeforeEach
    void setUp() {
        store = new InMemoryStorage<>();
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("blob")).thenReturn(store);
        policies = new BlobStoredAccessPolicies(storageFactory);
    }

    @Test
    void findsAPolicyByItsId() {
        container("c", Map.of(BlobServiceHandler.SIGNED_IDENTIFIERS_KEY, POLICIES));

        Optional<SignedIdentifiers.SignedIdentifier> found = policies.find("acct", "c", "p1");

        assertEquals("p1", found.orElseThrow().id());
        assertEquals("r", found.get().accessPolicy().permission());
        assertTrue(policies.find("acct", "c", "p2").isEmpty());
    }

    @Test
    void findsNothingWithoutAContainerOrPolicies() {
        container("bare", Map.of());

        assertTrue(policies.find("acct", "missing", "p1").isEmpty());
        assertTrue(policies.find("acct", "bare", "p1").isEmpty());
        assertTrue(policies.find("acct", " ", "p1").isEmpty());
        assertTrue(policies.find("acct", null, "p1").isEmpty());
        assertTrue(policies.find(null, "bare", "p1").isEmpty());
    }

    @Test
    void unreadablePoliciesGrantNothing() {
        container("broken", Map.of(BlobServiceHandler.SIGNED_IDENTIFIERS_KEY, "<SignedIdentifiers><Signed"));

        assertTrue(policies.find("acct", "broken", "p1").isEmpty());
    }

    private void container(String name, Map<String, String> metadata) {
        store.put(BlobServiceHandler.nsKey("acct", name),
                new StoredObject(name, new byte[0], metadata, Instant.now(), "etag"));
    }
}
