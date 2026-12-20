package io.floci.az.config;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.LegacyKeysInterceptor;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CoreLegacyConfigurationTest {
    @ConfigMapping(prefix = "floci-az")
    interface Settings {
        CoreDockerConfig docker();
        EmulatorConfig.StorageConfig storage();
    }

    private SmallRyeConfig config(Map<String, String> values) {
        return new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withInterceptors(new LegacyKeysInterceptor())
                .withDefaultValue("floci-az.storage.host-persistent-path", "./data")
                .withDefaultValue("floci-az.docker.network", "bundled-network")
                .withMapping(Settings.class)
                .withSources(new PropertiesConfigSource(values, "test", 250)).build();
    }

    @Test
    void legacyNetworkOverridesBundledDefault() {
        assertEquals("legacy-network", config(Map.of("floci-az.services.docker-network", "legacy-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

    @Test
    void canonicalNetworkWins() {
        assertEquals("canonical-network", config(Map.of("floci-az.services.docker-network", "legacy-network",
                "floci-az.docker.network", "canonical-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

    @Test
    void legacyStorageKeysConvertThroughRealMappings() {
        SmallRyeConfig config = config(Map.of(
                "floci-az.storage.services.blob.flush-interval-ms", "7312",
                "floci-az.storage.hybrid.flush-interval-ms", "9123",
                "floci-az.services.functions.docker-host-override", "legacy-host"));
        assertEquals(Duration.ofMillis(7312), config.getConfigMapping(Settings.class).storage().services().blob().flushInterval());
        assertEquals(Duration.ofMillis(9123), config.getConfigMapping(Settings.class).storage().hybrid().flushInterval());
        assertEquals("legacy-host", config.getConfigMapping(Settings.class).docker().hostOverride().orElseThrow());
    }

    @Test
    void canonicalStorageIntervalWins() {
        SmallRyeConfig config = config(Map.of(
                "floci-az.storage.services.blob.flush-interval-ms", "7312",
                "floci-az.storage.services.blob.flush-interval", "PT11S"));
        assertEquals(Duration.ofSeconds(11), config.getValue("floci-az.storage.services.blob.flush-interval", Duration.class));
    }
}
