package io.floci.az.core.storage;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.config.EmulatorConfig.ServiceStorageConfig;
import io.floci.az.core.StoredObject;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * floci-core's {@link StorageSettings}, read from floci-az's {@code floci-az.storage.*} configuration. Every floci-az
 * store holds {@link StoredObject} values under keys that already carry the account, so {@code create(name)} opens
 * the unscoped store {@code <name>.json} of that type, and the name is the service whose
 * {@code floci-az.storage.services.<service>} mode and flush interval apply.
 */
public final class EmulatorStorageSettings implements StorageSettings {

    static final String CONFIG_PREFIX = "floci-az";

    /** The value type of every floci-az store. */
    public static final TypeReference<Map<String, StoredObject>> STORED_OBJECTS = new TypeReference<>() {};

    private final EmulatorConfig config;

    public EmulatorStorageSettings(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public String persistentPath() {
        return config.storage().persistentPath();
    }

    @Override
    public String mode() {
        return config.storage().mode();
    }

    @Override
    public Optional<String> serviceMode(String service) {
        return serviceStorage(service).flatMap(ServiceStorageConfig::mode);
    }

    @Override
    public Duration hybridFlushInterval() {
        return Duration.ofMillis(config.storage().hybrid().flushIntervalMs());
    }

    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return serviceStorage(service).map(storage -> Duration.ofMillis(storage.flushIntervalMs()));
    }

    @Override
    public long walCompactionIntervalMs() {
        return config.storage().wal().compactionIntervalMs();
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.AZURE_BINARY;
    }

    @Override
    public Optional<TypeReference<? extends Map<String, ?>>> defaultValueType() {
        return Optional.of(STORED_OBJECTS);
    }

    @Override
    public String configPrefix() {
        return CONFIG_PREFIX;
    }

    /** The services with a {@code floci-az.storage.services.<service>} block; every other store uses the global settings. */
    private Optional<ServiceStorageConfig> serviceStorage(String service) {
        EmulatorConfig.ServicesStorageConfig services = config.storage().services();
        return switch (service) {
            case "blob" -> Optional.of(services.blob());
            case "queue" -> Optional.of(services.queue());
            case "table" -> Optional.of(services.table());
            case "appconfig" -> Optional.of(services.appConfig());
            // The Cosmos DB management plane keeps its accounts apart from the documents, in the Cosmos mode.
            case "cosmos", "cosmos-arm" -> Optional.of(services.cosmos());
            case "keyvault" -> Optional.of(services.keyVault());
            case "servicebus" -> Optional.of(services.serviceBus());
            case "sql" -> Optional.of(services.sql());
            case "monitor" -> Optional.of(services.monitor());
            case "email" -> Optional.of(services.email());
            case "search" -> Optional.of(services.search());
            case "iothub" -> Optional.of(services.iothub());
            case "cognitiveservices" -> Optional.of(services.cognitiveServices());
            case "containerapps" -> Optional.of(services.containerApps());
            case "directory" -> Optional.of(services.directory());
            default -> Optional.empty();
        };
    }
}
