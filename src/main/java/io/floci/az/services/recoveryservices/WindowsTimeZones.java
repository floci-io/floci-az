package io.floci.az.services.recoveryservices;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The time zone ids a backup policy accepts: the names Windows gives them, such as {@code Pacific Standard Time}.
 * Azure refuses the IANA ones. The list is that of the Unicode CLDR's {@code windowsZones.xml}, with the two obsolete
 * zones Windows still has.
 */
final class WindowsTimeZones {

    private static final String RESOURCE = "azure/windows-time-zones.txt";
    private static final Set<String> IDS = load();

    private WindowsTimeZones() {
    }

    static boolean contains(Object id) {
        return id instanceof String name && IDS.contains(name);
    }

    private static Set<String> load() {
        try (InputStream in = WindowsTimeZones.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource " + RESOURCE);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            return reader.lines().filter(line -> !line.isBlank()).collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
