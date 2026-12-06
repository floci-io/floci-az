package io.floci.az.core.storage;

import io.floci.az.config.EmulatorConfig;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Produces floci-core's {@link StorageFactory}, which is not a bean of its own, over floci-az's settings
 * ({@link EmulatorStorageSettings}). A graceful shutdown flushes and closes every store; the disposer releases the
 * data directory when the application stops without one.
 */
@ApplicationScoped
public class StorageFactoryProducer {

    @Produces
    @Singleton
    public StorageFactory storageFactory(EmulatorConfig config) {
        return new StorageFactory(new EmulatorStorageSettings(config));
    }

    void onShutdown(@Observes ShutdownEvent event, StorageFactory storageFactory) {
        storageFactory.shutdownAll();
    }

    void releaseDataDirectory(@Disposes StorageFactory storageFactory) {
        storageFactory.releaseDataDirectory();
    }
}
