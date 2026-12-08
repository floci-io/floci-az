package io.floci.az.services.web;

import io.floci.az.services.web.HostedSite.ConnectionString;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The container a site runs, derived from its ARM state the way App Service on Linux runs it.
 *
 * <p>A custom container site ({@code linuxFxVersion} {@code DOCKER|<image>}) runs that image, with the site's
 * {@code appCommandLine} appended to the run as the container's command, and serves HTTP on the port its
 * {@code WEBSITES_PORT} app setting names, 80 by default.
 *
 * <p>A code site ({@code NODE|20-lts}, {@code PYTHON|3.12}, {@code DOTNETCORE|8.0}, {@code JAVA|17-java17}) runs the
 * stack's official image with its active deployment's package in {@value #WWWROOT}, and serves on
 * {@code WEBSITES_PORT}, 8080 by default, which it is told in {@code PORT}. Its {@code appCommandLine} is run by a
 * shell there, else the stack's own way to start an app: {@code npm start} or the first of {@code server.js},
 * {@code app.js} and {@code index.js}; gunicorn on {@code app:app} or {@code application:app}; the one
 * {@code *.runtimeconfig.json}'s dll; {@code app.jar}, or the one jar. With the app setting
 * {@code SCM_DO_BUILD_DURING_DEPLOYMENT} true, a Node or Python site installs its dependencies first, as App Service's
 * build would.
 *
 * <p>The app setting {@code WEBSITE_RUN_FROM_PACKAGE} chooses the package: {@code 1} runs the active deployment as it
 * was deployed, with no build, and a URL runs the zip fetched from it each time the container starts, which needs no
 * deployment at all. A custom container site ignores it, as in Azure.
 *
 * <p>Both kinds get the site's app settings and connection strings as environment variables. Two containers are equal
 * when they would start the same way, so a site whose settings or deployment changed since its container started is
 * restarted on its next request.
 *
 * @param environment  {@code NAME=value} entries, in a stable order
 * @param command      the container's command, empty to keep the image's own
 * @param deploymentId the deployment whose package is copied into {@value #WWWROOT}; null for a container site, or
 *                     for a code site that runs from a package URL
 * @param packageUrl   the URL whose zip is copied into {@value #WWWROOT} instead; null unless
 *                     {@code WEBSITE_RUN_FROM_PACKAGE} names one
 */
record WebSiteContainer(String image, int port, List<String> environment, List<String> command,
                        String deploymentId, String packageUrl) {

    static final String DOCKER_PREFIX = "DOCKER|";
    static final int DEFAULT_PORT = 80;
    static final int CODE_DEFAULT_PORT = 8080;
    static final String PORT_SETTING = "WEBSITES_PORT";
    static final String BUILD_SETTING = "SCM_DO_BUILD_DURING_DEPLOYMENT";
    static final String RUN_FROM_PACKAGE_SETTING = "WEBSITE_RUN_FROM_PACKAGE";
    static final String WWWROOT = "/home/site/wwwroot";
    /** Variables App Service documents as read-only for a code stack: an app setting does not replace them. */
    private static final Set<String> READ_ONLY_PORTS = Set.of("PORT", "SERVER_PORT");

    /** A code stack and its version: {@code NODE|20-lts} is NODE 20. Group 1 the stack, group 2 the version. */
    private static final Pattern CODE_STACK = Pattern.compile("([A-Za-z]+)\\|(\\d+(?:\\.\\d+)*)(?:-[A-Za-z0-9.]*)?");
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

    /** The code stacks floci-az runs, with the official image of each version. */
    private enum Stack {
        NODE {
            @Override
            String image(String version) {
                return "node:" + major(version) + "-slim";
            }

            @Override
            String build() {
                return "if [ -f package.json ]; then npm install --no-audit --no-fund || exit 1; fi";
            }

            @Override
            String start() {
                return "if [ -f package.json ] && grep -q '\"start\"[[:space:]]*:' package.json; then exec npm start; fi\n"
                    + "for f in server.js app.js index.js; do if [ -f \"$f\" ]; then exec node \"$f\"; fi; done\n"
                    + fail("found no start script in package.json and no server.js, app.js or index.js; "
                    + "set the site's startup command (appCommandLine)");
            }
        },
        PYTHON {
            @Override
            String image(String version) {
                return "python:" + version + "-slim";
            }

            @Override
            String build() {
                return "if [ -f requirements.txt ]; then pip install --no-cache-dir -r requirements.txt || exit 1; fi";
            }

            @Override
            String start() {
                return "for m in app application; do if [ -f \"$m.py\" ] && command -v gunicorn >/dev/null; then "
                    + "exec gunicorn --bind=0.0.0.0:\"$PORT\" \"$m:app\"; fi; done\n"
                    + fail("needs app.py or application.py with gunicorn installed (list it in requirements.txt "
                    + "and set " + BUILD_SETTING + "=true), or the site's startup command (appCommandLine)");
            }
        },
        DOTNETCORE {
            @Override
            String image(String version) {
                return "mcr.microsoft.com/dotnet/aspnet:" + version;
            }

            @Override
            List<String> environment(int port) {
                return List.of("ASPNETCORE_URLS=http://+:" + port);
            }

            @Override
            String start() {
                return "set -- *.runtimeconfig.json\n"
                    + "if [ \"$#\" -eq 1 ] && [ -f \"$1\" ]; then exec dotnet \"${1%.runtimeconfig.json}.dll\"; fi\n"
                    + fail("found no single *.runtimeconfig.json to run; set the site's startup command "
                    + "(appCommandLine)");
            }
        },
        JAVA {
            @Override
            String image(String version) {
                return "eclipse-temurin:" + major(version) + "-jre";
            }

            @Override
            List<String> environment(int port) {
                return List.of("SERVER_PORT=" + port);
            }

            @Override
            String start() {
                return "if [ -f app.jar ]; then exec java -jar app.jar; fi\n"
                    + "set -- *.jar\n"
                    + "if [ \"$#\" -eq 1 ] && [ -f \"$1\" ]; then exec java -jar \"$1\"; fi\n"
                    + fail("found no app.jar and no single jar to run; set the site's startup command "
                    + "(appCommandLine)");
            }
        };

        abstract String image(String version);

        /** Variables the stack's runtime reads its port from, besides {@code PORT}. */
        List<String> environment(int port) {
            return List.of();
        }

        /** Installs the package's dependencies; empty for a stack whose packages are built before they are deployed. */
        String build() {
            return "";
        }

        abstract String start();

        private static String major(String version) {
            int dot = version.indexOf('.');
            return dot < 0 ? version : version.substring(0, dot);
        }

        private static String fail(String reason) {
            return "echo 'App Service: the deployed package " + reason.replace("'", "") + ".' >&2\nexit 1";
        }
    }

    WebSiteContainer {
        environment = List.copyOf(environment);
        command = List.copyOf(command);
    }

    /** A custom container site's container, which runs no deployed package. */
    WebSiteContainer(String image, int port, List<String> environment, List<String> command) {
        this(image, port, environment, command, null, null);
    }

    /**
     * The URL {@code WEBSITE_RUN_FROM_PACKAGE} names, null when it names none: unset, {@code 1} (the active
     * deployment) or another value. Kudu reads a value that starts with {@code http://} or {@code https://} as a URL.
     */
    static String runFromPackageUrl(Map<String, String> appSettings) {
        String value = appSettings.getOrDefault(RUN_FROM_PACKAGE_SETTING, "").trim();
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://") ? value : null;
    }

    /** Whether {@code WEBSITE_RUN_FROM_PACKAGE} is set, to {@code 1} or a URL: the package runs as it is, unbuilt. */
    static boolean runsFromPackage(Map<String, String> appSettings) {
        return "1".equals(appSettings.getOrDefault(RUN_FROM_PACKAGE_SETTING, "").trim())
            || runFromPackageUrl(appSettings) != null;
    }

    /** Whether {@code linuxFxVersion} names a container image rather than a code stack. */
    static boolean isContainerSite(String linuxFxVersion) {
        return linuxFxVersion != null
            && linuxFxVersion.regionMatches(true, 0, DOCKER_PREFIX, 0, DOCKER_PREFIX.length());
    }

    /**
     * The container {@code site} runs, served under {@code hostName}.
     *
     * @throws IllegalArgumentException when the site cannot run: it names no image and no code stack floci-az runs,
     *                                  is a code site with no deployment and no package URL, or its
     *                                  {@code WEBSITES_PORT} is not a port number. The message says why, for the page
     *                                  its host answers
     */
    static WebSiteContainer of(HostedSite site, String hostName) {
        if (isContainerSite(site.linuxFxVersion())) {
            String image = dockerHubName(site.linuxFxVersion().substring(DOCKER_PREFIX.length()).trim());
            if (image.isEmpty()) {
                throw new IllegalArgumentException("The site's linuxFxVersion names no image: '"
                    + site.linuxFxVersion() + "'.");
            }
            return new WebSiteContainer(image, port(site.appSettings(), DEFAULT_PORT),
                environment(site, hostName, List.of()), command(site.appCommandLine()));
        }
        Matcher matcher = site.linuxFxVersion() == null ? null : CODE_STACK.matcher(site.linuxFxVersion().trim());
        Stack stack = matcher != null && matcher.matches() ? stack(matcher.group(1)) : null;
        if (stack == null) {
            throw new IllegalArgumentException("floci-az runs App Service sites whose linuxFxVersion names a "
                + "container image (DOCKER|<image>) or a NODE, PYTHON, DOTNETCORE or JAVA stack; this site's is '"
                + site.linuxFxVersion() + "'.");
        }
        String packageUrl = runFromPackageUrl(site.appSettings());
        if (packageUrl == null && site.activeDeployment() == null) {
            throw new NoContentException();
        }
        int port = port(site.appSettings(), CODE_DEFAULT_PORT);
        List<String> stackEnvironment = new ArrayList<>();
        stackEnvironment.add("PORT=" + port);
        stackEnvironment.addAll(stack.environment(port));
        return new WebSiteContainer(stack.image(matcher.group(2)), port,
            environment(site, hostName, stackEnvironment), List.of("sh", "-c", script(site, stack)),
            packageUrl == null ? site.activeDeployment() : null, packageUrl);
    }

    /** A code site that nothing was deployed to yet, whose host answers App Service's placeholder page. */
    static final class NoContentException extends IllegalArgumentException {
        NoContentException() {
            super("The site has no deployed content.");
        }
    }

    private static Stack stack(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        for (Stack stack : Stack.values()) {
            if (stack.name().equals(upper)) {
                return stack;
            }
        }
        return null;
    }

    /**
     * The code site's start: in {@value #WWWROOT}, its build when asked for, then its startup command or the stack's.
     * A site that runs from a package is not built: App Service mounts that package as it is.
     */
    private static String script(HostedSite site, Stack stack) {
        StringBuilder script = new StringBuilder("cd " + WWWROOT + " || exit 1\n");
        String build = site.appSettings().getOrDefault(BUILD_SETTING, "").trim();
        if (("true".equalsIgnoreCase(build) || "1".equals(build)) && !stack.build().isEmpty()
            && !runsFromPackage(site.appSettings())) {
            script.append(stack.build()).append('\n');
        }
        String appCommandLine = site.appCommandLine();
        script.append(appCommandLine == null || appCommandLine.isBlank() ? stack.start() : appCommandLine.trim());
        return script.toString();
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

    static int port(Map<String, String> appSettings, int defaultPort) {
        String value = appSettings.get(PORT_SETTING);
        if (value == null || value.isBlank()) {
            return defaultPort;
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
     * The site's own variables first, then the stack's, then its connection strings under their type's prefix, then
     * its app settings, each group sorted by name so the order does not depend on how the settings were stored. An app
     * setting of the same name as an earlier variable comes later, so it is the one the container sees, except for
     * the ports App Service documents as read-only ({@code PORT}, {@code SERVER_PORT}): the port the site is published
     * on is {@code WEBSITES_PORT}'s, so a code stack is always told that one.
     */
    private static List<String> environment(HostedSite site, String hostName, List<String> stackEnvironment) {
        List<String> environment = new ArrayList<>();
        environment.add("WEBSITE_SITE_NAME=" + site.name());
        environment.add("WEBSITE_HOSTNAME=" + hostName);
        environment.add("WEBSITE_RESOURCE_GROUP=" + site.id().resourceGroup());
        environment.addAll(stackEnvironment);
        new TreeMap<>(site.connectionStrings()).forEach((name, connection) ->
            environment.add(connectionStringPrefix(connection) + name + "=" + connection.value()));
        new TreeMap<>(site.appSettings()).forEach((name, value) -> {
            if (!(READ_ONLY_PORTS.contains(name) && defines(stackEnvironment, name))) {
                environment.add(name + "=" + value);
            }
        });
        return environment;
    }

    private static boolean defines(List<String> environment, String name) {
        return environment.stream().anyMatch(variable -> variable.startsWith(name + "="));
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
