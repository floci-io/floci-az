package io.floci.az.core.auth;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real gates for tests that build a storage handler themselves: a mocked gate would refuse every write. */
public final class StorageAccountGates {

    private StorageAccountGates() {
    }

    /** A gate with every account open. */
    public static StorageAccountGate open() {
        return over(new InMemoryStorage<>());
    }

    static StorageAccountGate over(StorageBackend<String, StoredObject> store) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create(StorageAccountGate.STORE)).thenReturn(store);
        return new StorageAccountGate(factory);
    }
}
