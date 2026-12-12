package io.floci.az.core.auth;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

/**
 * The parts of a Queue or Table service SAS string-to-sign that changed with its signed version ({@code sv}), as
 * Learn's "Create a service SAS" lays them out. Queue and Table SAS start at 2012-02-12. From 2015-02-21 the
 * canonicalized resource starts with the service name ({@code /queue/account/queue}); before it, it is
 * {@code /account/queue}. From 2015-04-05 the signed IP ({@code sip}) and protocol ({@code spr}) follow the signed
 * identifier.
 */
public enum ServiceSasLayout {
    /** 2012-02-12 up to 2015-02-21: no service name in the resource, no IP or protocol. */
    ACCOUNT_RESOURCE(false, false),
    /** 2015-02-21: the service name in the resource, still no IP or protocol. */
    SERVICE_RESOURCE(true, false),
    /** 2015-04-05 and later. */
    IP_AND_PROTOCOL(true, true);

    private static final LocalDate FIRST = LocalDate.parse("2012-02-12");
    private static final LocalDate SERVICE_NAME = LocalDate.parse("2015-02-21");
    private static final LocalDate IP_PROTOCOL = LocalDate.parse("2015-04-05");

    private final boolean serviceName;
    private final boolean ipAndProtocol;

    ServiceSasLayout(boolean serviceName, boolean ipAndProtocol) {
        this.serviceName = serviceName;
        this.ipAndProtocol = ipAndProtocol;
    }

    /** The layout for signed version {@code version}, or empty for a version no Queue or Table SAS has. */
    public static Optional<ServiceSasLayout> forVersion(String version) {
        Optional<LocalDate> parsed = parse(version);
        if (parsed.isEmpty() || parsed.get().isBefore(FIRST)) {
            return Optional.empty();
        }
        if (!parsed.get().isBefore(IP_PROTOCOL)) {
            return Optional.of(IP_AND_PROTOCOL);
        }
        if (!parsed.get().isBefore(SERVICE_NAME)) {
            return Optional.of(SERVICE_RESOURCE);
        }
        return Optional.of(ACCOUNT_RESOURCE);
    }

    /** The canonicalized resource of {@code name} in {@code account}'s {@code service} ({@code queue}, {@code table}). */
    public String canonicalResource(String service, String account, String name) {
        if (!serviceName) {
            return "/" + account + "/" + name;
        }
        return "/" + service + "/" + account + "/" + name;
    }

    /** The signed IP and protocol fields as this layout signs them: both, or none. */
    public List<String> ipAndProtocol(String ip, String protocol) {
        if (!ipAndProtocol) {
            return List.of();
        }
        return List.of(ip, protocol);
    }

    private static Optional<LocalDate> parse(String version) {
        if (version == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(version));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
