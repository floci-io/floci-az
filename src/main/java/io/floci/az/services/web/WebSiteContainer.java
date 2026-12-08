package io.floci.az.services.web;

import io.floci.az.services.web.HostedSite.ConnectionString;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The container a site runs, derived from its ARM state the way App Service on Linux runs a custom container: the
 * image named by {@code linuxFxVersion} ({@code DOCKER|<image>}), the site's {@code appCommandLine} appended to the
 * run as the container's command, its app settings and connection strings as environment variables, and HTTP served
 * on the port its {@code WEBSITES_PORT} app setting names, 80 by default.
 *
 * <p>Two containers are equal when they would start the same way, so a site whose settings changed since its
 * container started is restarted on its next request.
 *
 * @param environment {@code NAME=value} entries, in a stable order
 * @param command     the container's command, empty to keep the image's own
 */
record WebSiteContainer(String image, int port, List<String> environment, List<String> command) {

    static final String DOCKER_PREFIX = "DOCKER|";
    static final int DEFAULT_PORT = 80;
    static final String PORT_SETTING = "WEBSITES_PORT";
    private static final List<String> DOCKER_HUB_HOSTS =
        List.of("index.docker.io/", "registry-1.docker.io/", "docker.io/");

    /**
     * App Service's environment variable prefix for each {@code ConnectionStringType}, keyed lowercased. A type with
     * no prefix of its own gets {@code CUSTOMCONNSTR_}, as {@code Custom} does.
     */
    private static final Map<String, String> CONNECTION_STRING_PREFIXES = Map.ofEntries(
        Map.entry("sqlserver", "SQLCONNSTR_"),
        Map.entry("sqlazure", "SQLAZURECONNSTR_"),
        Map.entry("mysql", "MYSQLCONNSTR_"),
        Map.entry("postgresql", "POSTGRESQLCONNSTR_"),
        Map.entry("notificationhub", "NOTIFICATIONHUBCONNSTR_"),
        Map.entry("servicebus", "SERVICEBUSCONNSTR_"),
        Map.entry("eventhub", "EVENTHUBCONNSTR_"),
        Map.entry("docdb", "DOCDBCONNSTR_"),
        Map.entry("rediscache", "REDISCACHECONNSTR_"),
        Map.entry("custom", "CUSTOMCONNSTR_"));

    WebSiteContainer {
        environment = List.copyOf(environment);
        command = List.copyOf(command);
    }

    /** Whether {@code linuxFxVersion} names a container image, which is the only kind of site floci-az runs. */
    static boolean isContainerSite(String linuxFxVersion) {
        return linuxFxVersion != null
            && linuxFxVersion.regionMatches(true, 0, DOCKER_PREFIX, 0, DOCKER_PREFIX.length());
    }

    /**
     * The container {@code site} runs, served under {@code hostName}; empty when its {@code linuxFxVersion} names no
     * image.
     *
     * @throws IllegalArgumentException when {@code WEBSITES_PORT} is not a port number
     */
    static Optional<WebSiteContainer> of(HostedSite site, String hostName) {
        if (!isContainerSite(site.linuxFxVersion())) {
            return Optional.empty();
        }
        String image = dockerHubName(site.linuxFxVersion().substring(DOCKER_PREFIX.length()).trim());
        if (image.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new WebSiteContainer(image, port(site.appSettings()), environment(site, hostName),
            command(site.appCommandLine())));
    }

    /**
     * The image name without a Docker Hub host. azurerm writes the registry into {@code linuxFxVersion}
     * ({@code DOCKER|index.docker.io/hashicorp/http-echo:latest}), which App Service pulls, but Docker refuses a pull
     * of {@code index.docker.io/...}: Docker Hub images are named without their host.
     */
    static String dockerHubName(String image) {
        for (String host : DOCKER_HUB_HOSTS) {
            if (image.regionMatches(true, 0, host, 0, host.length())) {
                return image.substring(host.length());
            }
        }
        return image;
    }

    static int port(Map<String, String> appSettings) {
        String value = appSettings.get(PORT_SETTING);
        if (value == null || value.isBlank()) {
            return DEFAULT_PORT;
        }
        try {
            int port = Integer.parseInt(value.trim());
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Reported below with the setting's value, as for an out-of-range number.
        }
        throw new IllegalArgumentException(PORT_SETTING + " must be a port number from 1 to 65535, not '"
            + value + "'");
    }

    /**
     * The site's own variables first, then its connection strings under their type's prefix, then its app settings,
     * each group sorted by name so the order does not depend on how the settings were stored.
     */
    private static List<String> environment(HostedSite site, String hostName) {
        List<String> environment = new ArrayList<>();
        environment.add("WEBSITE_SITE_NAME=" + site.name());
        environment.add("WEBSITE_HOSTNAME=" + hostName);
        environment.add("WEBSITE_RESOURCE_GROUP=" + site.id().resourceGroup());
        new TreeMap<>(site.connectionStrings()).forEach((name, connection) ->
            environment.add(connectionStringPrefix(connection) + name + "=" + connection.value()));
        new TreeMap<>(site.appSettings()).forEach((name, value) -> environment.add(name + "=" + value));
        return environment;
    }

    private static String connectionStringPrefix(ConnectionString connection) {
        String type = connection.type() == null ? "" : connection.type().toLowerCase(Locale.ROOT);
        return CONNECTION_STRING_PREFIXES.getOrDefault(type, "CUSTOMCONNSTR_");
    }

    /** The characters a backslash escapes inside double quotes, as in a POSIX shell; before any other it is kept. */
    private static final String DOUBLE_QUOTE_ESCAPES = "$`\"\\\n";

    /**
     * {@code appCommandLine} split into arguments as a POSIX shell would split the end of a {@code docker run}: on
     * whitespace, with single or double quotes grouping. A backslash escapes the next character outside quotes; inside
     * double quotes it escapes only {@code $}, {@code `}, {@code "}, {@code \} and a newline, and is kept before any
     * other character. A backslash before a newline joins the lines.
     */
    static List<String> command(String appCommandLine) {
        List<String> arguments = new ArrayList<>();
        if (appCommandLine == null || appCommandLine.isBlank()) {
            return arguments;
        }
        StringBuilder current = new StringBuilder();
        boolean inArgument = false;
        char quote = 0;
        for (int i = 0; i < appCommandLine.length(); i++) {
            char c = appCommandLine.charAt(i);
            if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '\\' && i + 1 < appCommandLine.length()) {
                char next = appCommandLine.charAt(++i);
                if (quote == '"' && DOUBLE_QUOTE_ESCAPES.indexOf(next) < 0) {
                    current.append(c);
                }
                if (next != '\n') {
                    current.append(next);
                    inArgument = true;
                }
            } else if (quote == '"') {
                if (c == '"') {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                inArgument = true;
            } else if (Character.isWhitespace(c)) {
                if (inArgument) {
                    arguments.add(current.toString());
                    current.setLength(0);
                    inArgument = false;
                }
            } else {
                current.append(c);
                inArgument = true;
            }
        }
        if (inArgument) {
            arguments.add(current.toString());
        }
        return arguments;
    }
}
