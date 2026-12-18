package io.floci.az.config;

import io.floci.core.config.LegacyKey;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;

import java.nio.file.Path;
import java.util.List;

/** floci-az as floci-core sees it. Listed in {@code META-INF/services/io.floci.core.identity.EmulatorIdentity}. */
public final class AzIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci-az";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci-az/init");
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.AZURE_BINARY;
    }

    @Override
    public List<LegacyKey> legacyKeys() {
        return List.of(
                new LegacyKey("storage.hybrid.flush-interval-ms", "storage.hybrid.flush-interval",
                        LegacyKey.Conversion.MILLIS_TO_DURATION),
                new LegacyKey("storage.services.*.flush-interval-ms", "storage.services.*.flush-interval",
                        LegacyKey.Conversion.MILLIS_TO_DURATION),
                new LegacyKey("services.functions.docker-host-override", "docker.host-override"));
    }
}
