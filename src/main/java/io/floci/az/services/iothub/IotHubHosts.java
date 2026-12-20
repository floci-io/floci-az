package io.floci.az.services.iothub;

import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Hub host names, {@code {hub}.azure-devices.net} ({@code .us} in the US Government cloud): the suffixes of every
 * cloud whose IoT Hub suffix the catalog settles, read from the catalog rather than spelled here.
 */
public final class IotHubHosts {

    /** A hub name and the cloud whose suffix its host name carries. */
    public record HubHost(CloudProfile cloud, String name) {}

    /** The host suffixes, lower case and with their leading dot: {@code .azure-devices.net}. */
    public static final List<String> SUFFIXES = CloudCatalog.all().stream()
            .flatMap(cloud -> cloud.suffix(CloudSuffix.IOTHUB).stream())
            .map(suffix -> "." + suffix.toLowerCase(Locale.ROOT))
            .distinct()
            .toList();

    private IotHubHosts() {}

    /** Whether {@code host} ends in a hub host suffix, in any case. */
    public static boolean isHubHost(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return SUFFIXES.stream().anyMatch(lower::endsWith);
    }

    /**
     * The hub name and cloud of {@code host}, such as {@code my-hub.azure-devices.net}; empty when it is no hub host
     * name or the part before the suffix is no single label.
     */
    public static Optional<HubHost> parse(String host) {
        if (host == null) {
            return Optional.empty();
        }
        String lower = host.toLowerCase(Locale.ROOT);
        for (CloudProfile cloud : CloudCatalog.all()) {
            Optional<String> suffix = cloud.suffix(CloudSuffix.IOTHUB);
            if (suffix.isEmpty() || !lower.endsWith("." + suffix.get().toLowerCase(Locale.ROOT))) {
                continue;
            }
            String name = lower.substring(0, lower.length() - suffix.get().length() - 1);
            if (name.isEmpty() || name.contains(".")) {
                return Optional.empty();
            }
            return Optional.of(new HubHost(cloud, name));
        }
        return Optional.empty();
    }
}
