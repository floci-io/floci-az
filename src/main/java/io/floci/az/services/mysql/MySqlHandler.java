package io.floci.az.services.mysql;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalName;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.arm.GlobalNameSource;
import io.floci.az.core.arm.ResourceIndexContributor;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HTTP handler for Azure Database for MySQL (Flexible Server) management-plane requests
 * ({@code Microsoft.DBforMySQL/flexibleServers}).
 *
 * <h2>Implemented operations</h2>
 * <ul>
 *   <li>Flexible servers: create (PUT), get, list, update (PATCH), delete, checkNameAvailability</li>
 *   <li>Databases: create (PUT), get, list, delete</li>
 *   <li>Firewall rules: create, get, list, delete</li>
 *   <li>Configurations: get, list, put</li>
 *   <li>Microsoft Entra administrator: create (PUT), get, list, delete</li>
 *   <li>Convenience: {@code /connect} — returns all connection string formats</li>
 * </ul>
 *
 * <p>Mirrors {@link io.floci.az.services.postgres.PostgresHandler}.
 */
@ApplicationScoped
public class MySqlHandler implements AzureServiceHandler, Resettable, ResourceIndexContributor, GlobalNameSource {

    private static final Logger LOG = Logger.getLogger(MySqlHandler.class);
    private static final String TYPE = "Microsoft.DBforMySQL/flexibleServers";

    private static final String NAMESPACE = "Microsoft.DBforMySQL";

    /** The one name {@code AdministratorName} declares: a server has a single Microsoft Entra administrator. */
    private static final String ADMINISTRATOR_NAME = "ActiveDirectory";
    /** The members of {@code AdministratorProperties}, every one a string. */
    private static final List<String> ADMINISTRATOR_MEMBERS =
        List.of("administratorType", "login", "sid", "tenantId", "identityResourceId");

    private final EmulatorConfig config;
    private final MySqlState state;
    private final MySqlServerManager serverManager;
    private final GlobalNameRegistry names;

    private final ObjectMapper mapper = CoreJackson.jsonMapper();

    private final ConcurrentHashMap<String, Object> startLocks = new ConcurrentHashMap<>();

    /**
     * Held while a create claims a server and while a delete decides whether to free its name, so a delete cannot
     * free the name of a server created again at its id in between.
     */
    private final Object serverNames = new Object();

    private final CloudDefaults defaults;

    @Inject
    public MySqlHandler(EmulatorConfig config, MySqlState state, MySqlServerManager serverManager,
                        GlobalNameRegistry names,
                        CloudDefaults defaults) {
        this.defaults = defaults;
        this.config = config;
        this.state = state;
        this.serverManager = serverManager;
        this.names = names;
    }

    @Override public String getServiceType()           { return "mysql"; }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().mysql().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .account("-mysql", "mysql")
                .provider("Microsoft.DBforMySQL")
                .build();
    }

    @Override
    public Response handle(AzureRequest request) {
        String tail = extractMysqlPath(request.resourcePath());
        String method = request.method();

        LOG.debugf("MySqlHandler: %s %s → tail=%s", method, request.resourcePath(), tail);

        if (tail.endsWith("checkNameAvailability") && "POST".equals(method)) {
            return handleCheckNameAvailability(request);
        }

        if (tail.matches("flexibleServers/[^/]+/connect")) {
            return handleServerConnect(request, segment(tail, 1));
        }

        if (tail.matches("flexibleServers/[^/]+/administrators/[^/]+")) {
            return handleAdministrator(method, request, segment(tail, 1), segment(tail, 3));
        }
        if (tail.matches("flexibleServers/[^/]+/administrators")) {
            return handleAdministratorList(method, request, segment(tail, 1));
        }

        if (tail.matches("flexibleServers/[^/]+/configurations/[^/]+")) {
            return handleConfiguration(method, request, segment(tail, 1), segment(tail, 3));
        }
        if (tail.matches("flexibleServers/[^/]+/configurations")) {
            return handleConfigurationList(request, segment(tail, 1));
        }

        if (tail.matches("flexibleServers/[^/]+/firewallRules/[^/]+")) {
            return handleFirewallRule(method, request, segment(tail, 1), segment(tail, 3));
        }
        if (tail.matches("flexibleServers/[^/]+/firewallRules")) {
            return handleFirewallRuleList(method, request, segment(tail, 1));
        }

        if (tail.matches("flexibleServers/[^/]+/databases/[^/]+")) {
            return handleDatabase(method, request, segment(tail, 1), segment(tail, 3));
        }
        if (tail.matches("flexibleServers/[^/]+/databases")) {
            return handleDatabaseList(request, segment(tail, 1));
        }

        if (tail.matches("flexibleServers/[^/]+")) {
            return handleServer(method, request, segment(tail, 1));
        }
        if ("flexibleServers".equalsIgnoreCase(tail) || tail.isEmpty()) {
            return handleServerList(request);
        }

        return Response.status(Response.Status.NOT_FOUND)
            .entity(Map.of("error", "Unknown MySQL path: " + tail))
            .build();
    }

    // ── checkNameAvailability ─────────────────────────────────────────────────

    /** Whether the name is owned, answered from the {@link GlobalNameRegistry} in the shape it always had. */
    private Response handleCheckNameAvailability(AzureRequest request) {
        try {
            JsonNode body = readBody(request.bodyStream());
            String name = body.path("name").asString();
            boolean available = names.owner(cloud(request), CloudSuffix.MYSQL, name).isEmpty();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("nameAvailable", available);
            resp.put("name", name);
            resp.put("reason", available ? null : "AlreadyExists");
            resp.put("message", available ? null : "Server name '" + name + "' is already taken.");
            return Response.ok(resp).build();
        } catch (Exception e) {
            return badRequest("Invalid request body: " + e.getMessage());
        }
    }

    // ── Servers ───────────────────────────────────────────────────────────────

    private Response handleServer(String method, AzureRequest request, String serverName) {
        return switch (method) {
            case "PUT"    -> createOrUpdateServer(request, serverName, false);
            case "PATCH"  -> createOrUpdateServer(request, serverName, true);
            case "GET"    -> getServer(request, serverName);
            case "DELETE" -> deleteServer(request, serverName);
            default       -> methodNotAllowed();
        };
    }

    private Response createOrUpdateServer(AzureRequest request, String serverName, boolean isPatch) {
        if (!config.services().mysql().enabled()) return serviceDisabled();

        try {
            JsonNode body  = readBody(request.bodyStream());
            JsonNode props = body.path("properties");
            JsonNode sku   = body.path("sku");
            Map<String, String> tags = parseTags(body.path("tags"));
            String sub = extractSubscriptionId(request.resourcePath());
            String rg  = extractResourceGroup(request.resourcePath());

            // A name another resource owns never reaches here through an ARM path: the gate's GlobalNameRule
            // answers the conflict before this runs.
            boolean isNew = server(request, serverName).isEmpty();

            if (isPatch && isNew) {
                return notFound("Server '" + serverName + "' not found");
            }

            if (isNew) {
                String login    = props.path("administratorLogin").asString();
                String password = props.path("administratorLoginPassword").asString();
                if (login.isBlank())    return badRequest("administratorLogin is required");
                if (password.isBlank()) return badRequest("administratorLoginPassword is required");

                String location = body.path("location").asString(defaults.defaultLocation(request.scope()));
                String version  = props.path("version").asString("8.0.21");
                int storageGB   = props.path("storage").path("storageSizeGB").asInt(20);
                String skuName  = sku.path("name").asString("Standard_B1ms");
                String skuTier  = sku.path("tier").asString("Burstable");

                MySqlState.ServerEntry entry = new MySqlState.ServerEntry(
                    serverName, sub, rg, location, version, login, password,
                    skuName, skuTier, storageGB,
                    null, 0, "localhost", tags,
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    Instant.now(), MySqlServerSettings.created(props), null);
                // The gate reserved the name already for an ARM create (this finds it OWNED); a create outside the
                // gate reserves it here, so an ARM create in flight and this one cannot both claim it.
                GlobalNameRegistry.Reservation reservation = names.reserve(cloud(request), CloudSuffix.MYSQL,
                    serverName, MySqlState.serverId(entry));
                if (reservation.outcome() == GlobalNameRegistry.Outcome.TAKEN) {
                    return nameTaken(request, serverName);
                }
                try {
                    Optional<Response> createdResponse = createServer(request, entry);
                    if (createdResponse.isPresent()) {
                        return createdResponse.get();
                    }
                } finally {
                    // A no-op once the create committed the name, and for a reservation this request did not make.
                    names.releasePending(cloud(request), CloudSuffix.MYSQL, serverName, reservation.token());
                }
                // The name was claimed between the lookup and this write. A concurrent create of this server
                // takes this request as an update; a server of this name elsewhere is a conflict.
                if (server(request, serverName).isEmpty()) {
                    return nameTaken(request, serverName);
                }
            }

            String password = props.path("administratorLoginPassword").asString("");

            // Rotate-then-commit runs under the start lock so a concurrent /connect or GET
            // cannot start a container with the pre-update password between the rotation
            // decision and the state commit. Rotation happens BEFORE the commit: if ALTER USER
            // fails, state keeps the password the container still accepts. A server without a
            // container skips rotation — ensureStarted below initializes the fresh container
            // with the committed password.
            MySqlState.ServerEntry updated;
            Object lock = startLocks.computeIfAbsent(serverName.toLowerCase(), k -> new Object());
            synchronized (lock) {
                // Everything below reads the entry as it is now. The wait for the lock can outlast
                // a delete and another scope's claim of the name, which this scope no longer reaches,
                // and an earlier queued update may have changed the fields this request leaves out.
                Optional<MySqlState.ServerEntry> current = server(request, serverName);
                if (current.isEmpty()) {
                    return notFound("Server '" + serverName + "' not found");
                }
                MySqlState.ServerEntry live = current.get();
                String version  = props.path("version").asString(live.version());
                int storageGB   = props.path("storage").path("storageSizeGB").asInt(live.storageSizeGB());
                String skuName  = sku.path("name").asString(live.skuName());
                String skuTier  = sku.path("tier").asString(live.skuTier());
                Map<String, String> mergedTags = body.has("tags") ? tags : live.tags();

                boolean passwordChanged = !password.isBlank()
                    && !password.equals(live.administratorLoginPassword());
                if (passwordChanged && !config.services().mysql().mocked() && live.containerId() != null) {
                    serverManager.rotateAdminPassword(live, password);
                }
                updated = new MySqlState.ServerEntry(
                    live.serverName(), live.subscriptionId(), live.resourceGroupName(),
                    live.location(), version, live.administratorLogin(),
                    password.isBlank() ? live.administratorLoginPassword() : password,
                    skuName, skuTier, storageGB,
                    live.containerId(), live.hostPort(), live.host(), mergedTags,
                    live.databases(), live.firewallRules(), live.configurations(),
                    live.createdAt(), live.settings().updated(props), live.administrator());
                // Delete does not take the start lock, so the server can go away while the
                // rotation runs. Writing it back would resurrect a name another scope may claim.
                if (!state.replaceServer(live, updated)) {
                    return notFound("Server '" + serverName + "' not found");
                }
            }
            if (!config.services().mysql().mocked()) {
                updated = ensureStarted(updated);
            }
            return Response.status(200).entity(serverResponse(updated)).build();

        } catch (Exception e) {
            LOG.errorf(e, "Error creating MySQL server %s", serverName);
            return Response.status(500).entity(Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    /**
     * Claims {@code claimed} and starts its container: the 201, or the container failure. Empty when another
     * create stored the name first.
     */
    private Optional<Response> createServer(AzureRequest request, MySqlState.ServerEntry claimed) {
        String serverName = claimed.serverName();
        synchronized (serverNames) {
            if (!state.claimServer(claimed)) {
                return Optional.empty();
            }
        }
        if (config.services().mysql().mocked()) {
            return Optional.of(created(request, claimed));
        }

        MySqlState.ServerEntry entry;
        try {
            Object lock = startLocks.computeIfAbsent(serverName.toLowerCase(), k -> new Object());
            synchronized (lock) {
                Optional<MySqlState.ServerEntry> current = state.getServer(MySqlState.serverId(claimed));
                if (current.isPresent() && current.get().containerId() != null) {
                    entry = current.get();
                } else {
                    entry = serverManager.startServer(claimed);
                    Optional<MySqlState.ServerEntry> attached = state.attachContainer(entry);
                    if (attached.isPresent()) {
                        entry = attached.get();
                    } else {
                        // Deleted while its container started: writing it back would resurrect
                        // a name another subscription may have claimed since.
                        stopQuietly(entry);
                    }
                }
            }
        } catch (Exception e) {
            state.releaseClaim(claimed);
            LOG.errorf(e, "Failed to start MySQL container for server=%s", serverName);
            return Optional.of(Response.status(500)
                .entity(Map.of("error", "ContainerStartFailed", "message", String.valueOf(e.getMessage())))
                .build());
        }
        return Optional.of(created(request, entry));
    }

    /**
     * Rehydrate on read: clients (azurerm refresh, SDK pollers, list data sources) expect a
     * persisted server to be Ready after an emulator restart, not Creating. Best-effort — a
     * read must never fail because the container could not come back; the entry then reports
     * its current state instead.
     */
    private MySqlState.ServerEntry rehydrateBestEffort(MySqlState.ServerEntry entry) {
        if (config.services().mysql().mocked() || entry.containerId() != null) {
            return entry;
        }
        try {
            return ensureStarted(entry);
        } catch (Exception e) {
            LOG.warnf(e, "Rehydrate failed for MySQL server %s — reporting current state",
                entry.serverName());
            return entry;
        }
    }

    private Response getServer(AzureRequest request, String serverName) {
        return server(request, serverName)
            .map(s -> Response.ok(serverResponse(rehydrateBestEffort(s))).build())
            .orElse(notFound("Server '" + serverName + "' not found"));
    }

    private Response deleteServer(AzureRequest request, String serverName) {
        Optional<MySqlState.ServerEntry> entry = server(request, serverName);
        if (entry.isEmpty()) return notFound("Server '" + serverName + "' not found");
        state.removeServer(MySqlState.serverId(entry.get()));
        releaseNameIfGone(cloud(request), entry.get());
        try { serverManager.stopServer(entry.get()); } catch (Exception e) {
            LOG.warnf(e, "Error stopping MySQL container for server %s", serverName);
        }
        return Response.status(204).build();
    }

    /**
     * Frees the name of a deleted server, unless a create stored a server at its id again since: that create's
     * commit holds the name now. Creates claim under the same lock, so none lands between the check and the release.
     */
    void releaseNameIfGone(CloudProfile cloud, MySqlState.ServerEntry deleted) {
        ArmResourceId id = MySqlState.serverId(deleted);
        synchronized (serverNames) {
            if (state.getServer(id).isEmpty()) {
                names.release(cloud, CloudSuffix.MYSQL, deleted.serverName(), id);
            }
        }
    }

    private Response handleServerList(AzureRequest request) {
        String sub = extractSubscriptionId(request.resourcePath());
        // A path with no resourceGroups segment lists the subscription; a group named "default" is a group.
        Optional<String> rg = request.resourceGroup();
        List<MySqlState.ServerEntry> servers = rg.isEmpty()
            ? state.listServersBySubscription(sub)
            : state.listServersByResourceGroup(sub, rg.get());
        List<Map<String, Object>> value = servers.stream()
            .map(this::rehydrateBestEffort)
            .map(this::serverResponse)
            .toList();
        return Response.ok(Map.of("value", value)).build();
    }

    // ── Databases ─────────────────────────────────────────────────────────────

    private Response handleDatabase(String method, AzureRequest request,
                                    String serverName, String dbName) {
        return switch (method) {
            case "PUT"    -> createOrUpdateDatabase(request, serverName, dbName);
            case "GET"    -> getDatabase(request, serverName, dbName);
            case "DELETE" -> deleteDatabase(request, serverName, dbName);
            default       -> methodNotAllowed();
        };
    }

    private Response createOrUpdateDatabase(AzureRequest request, String serverName, String dbName) {
        Optional<MySqlState.ServerEntry> serverOpt = server(request, serverName);
        if (serverOpt.isEmpty()) return notFound("Server '" + serverName + "' not found");

        try {
            JsonNode body  = readBody(request.bodyStream());
            JsonNode props = body.path("properties");
            String charset   = props.path("charset").asString("");
            String collation = props.path("collation").asString("");

            // On Azure the database exists once the PUT completes, so a running server creates it now. charset
            // and collation are kept as sent; the database takes the server's defaults. The engine change and the
            // state write happen under the server's lock, so a concurrent PUT or DELETE cannot leave them apart.
            // The server is read again inside the lock: a container that started while this request waited
            // (a restored server brought up by /connect) is only visible there.
            boolean isNew;
            MySqlState.DatabaseEntry db;
            MySqlState.ServerEntry server;
            synchronized (serverLock(serverName)) {
                Optional<MySqlState.ServerEntry> current = server(request, serverName);
                if (current.isEmpty()) {
                    return notFound("Server '" + serverName + "' not found");
                }
                server = current.get();
                isNew = !state.databaseExists(serverName, dbName);
                String name = storedDatabaseName(serverName, dbName);
                if (hasDataPlane(server)) {
                    serverManager.createDatabase(server, name);
                }
                db = MySqlState.DatabaseEntry.create(name, serverName, charset, collation);
                state.putDatabase(serverName, db);
            }

            return Response.status(isNew ? 201 : 200)
                .entity(databaseResponse(db, server))
                .build();
        } catch (Exception e) {
            LOG.errorf(e, "Error creating database %s on server %s", dbName, serverName);
            return Response.status(500).entity(Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    private Response getDatabase(AzureRequest request, String serverName, String dbName) {
        Optional<MySqlState.ServerEntry> serverOpt = server(request, serverName);
        if (serverOpt.isEmpty()) return notFound("Server '" + serverName + "' not found");
        return state.getDatabase(serverName, dbName)
            .map(db -> Response.ok(databaseResponse(db, serverOpt.get())).build())
            .orElse(notFound("Database '" + dbName + "' not found on server '" + serverName + "'"));
    }

    private Response deleteDatabase(AzureRequest request, String serverName, String dbName) {
        Optional<MySqlState.ServerEntry> serverOpt = server(request, serverName);
        if (serverOpt.isEmpty()) return notFound("Server '" + serverName + "' not found");
        synchronized (serverLock(serverName)) {
            // Read again inside the lock, for the container a concurrent start attached while this request waited.
            Optional<MySqlState.ServerEntry> current = server(request, serverName);
            if (current.isEmpty()) {
                return notFound("Server '" + serverName + "' not found");
            }
            if (!state.databaseExists(serverName, dbName))
                return notFound("Database '" + dbName + "' not found");
            if (hasDataPlane(current.get())) {
                try {
                    serverManager.dropDatabase(current.get(), storedDatabaseName(serverName, dbName));
                } catch (RuntimeException e) {
                    LOG.errorf(e, "Error dropping database %s on server %s", dbName, serverName);
                    return Response.status(500).entity(Map.of("error", String.valueOf(e.getMessage()))).build();
                }
            }
            state.removeDatabase(serverName, dbName);
        }
        return Response.status(204).build();
    }

    /**
     * The spelling a database was created with. State matches names case-insensitively, as ARM does, but database
     * names are case-sensitive in MySQL on Linux, so every statement names the database as it was first created.
     */
    private String storedDatabaseName(String serverName, String dbName) {
        return state.getDatabase(serverName, dbName).map(MySqlState.DatabaseEntry::databaseName).orElse(dbName);
    }

    private Object serverLock(String serverName) {
        return startLocks.computeIfAbsent(serverName.toLowerCase(), k -> new Object());
    }

    /** Whether the server has a running MySQL to apply database changes to. */
    private boolean hasDataPlane(MySqlState.ServerEntry server) {
        return !config.services().mysql().mocked() && server.containerId() != null;
    }

    /**
     * Creates, in a restored server whose container just started, the databases its state holds: it comes back
     * with its databases but a fresh, empty container. A failure is logged, not thrown: the server
     * itself is up, and a later PUT of the database creates it.
     */
    private void replayDatabases(MySqlState.ServerEntry server) {
        for (MySqlState.DatabaseEntry database : server.databases().values()) {
            try {
                serverManager.createDatabase(server, database.databaseName());
            } catch (RuntimeException e) {
                LOG.errorf(e, "Could not recreate database %s on MySQL server %s", database.databaseName(),
                    server.serverName());
            }
        }
    }

    private Response handleDatabaseList(AzureRequest request, String serverName) {
        Optional<MySqlState.ServerEntry> serverOpt = server(request, serverName);
        if (serverOpt.isEmpty()) return notFound("Server '" + serverName + "' not found");
        List<Map<String, Object>> value = state.listDatabases(serverName).stream()
            .map(db -> databaseResponse(db, serverOpt.get()))
            .toList();
        return Response.ok(Map.of("value", value)).build();
    }

    // ── Firewall rules ────────────────────────────────────────────────────────

    private Response handleFirewallRule(String method, AzureRequest request,
                                        String serverName, String ruleName) {
        if (server(request, serverName).isEmpty())
            return notFound("Server '" + serverName + "' not found");
        return switch (method) {
            case "PUT"    -> createFirewallRule(request, serverName, ruleName);
            case "GET"    -> state.getFirewallRule(serverName, ruleName)
                                  .map(r -> Response.ok(firewallRuleResponse(r, serverName)).build())
                                  .orElse(notFound("Firewall rule '" + ruleName + "' not found"));
            case "DELETE" -> {
                if (!state.getFirewallRule(serverName, ruleName).isPresent())
                    yield notFound("Firewall rule '" + ruleName + "' not found");
                state.removeFirewallRule(serverName, ruleName);
                yield Response.status(204).build();
            }
            default -> methodNotAllowed();
        };
    }

    private Response createFirewallRule(AzureRequest request, String serverName, String ruleName) {
        try {
            JsonNode body  = readBody(request.bodyStream());
            JsonNode props = body.path("properties");
            String start   = props.path("startIpAddress").asString();
            String end     = props.path("endIpAddress").asString();
            if (start.isBlank() || end.isBlank())
                return badRequest("startIpAddress and endIpAddress are required");
            boolean isNew = !state.getFirewallRule(serverName, ruleName).isPresent();
            MySqlState.FirewallRule rule = new MySqlState.FirewallRule(ruleName, start, end);
            state.putFirewallRule(serverName, rule);
            return Response.status(isNew ? 201 : 200)
                .entity(firewallRuleResponse(rule, serverName)).build();
        } catch (Exception e) {
            return badRequest("Invalid firewall rule body: " + e.getMessage());
        }
    }

    private Response handleFirewallRuleList(String method, AzureRequest request, String serverName) {
        if (server(request, serverName).isEmpty())
            return notFound("Server '" + serverName + "' not found");
        if ("GET".equals(method)) {
            List<Map<String, Object>> value = state.listFirewallRules(serverName).stream()
                .map(r -> firewallRuleResponse(r, serverName))
                .toList();
            return Response.ok(Map.of("value", value)).build();
        }
        return methodNotAllowed();
    }

    // ── Configurations ──────────────────────────────────────────────────────────

    private Response handleConfiguration(String method, AzureRequest request,
                                         String serverName, String cfgName) {
        if (server(request, serverName).isEmpty())
            return notFound("Server '" + serverName + "' not found");
        return switch (method) {
            case "PUT", "PATCH" -> {
                try {
                    JsonNode body = readBody(request.bodyStream());
                    String value  = body.path("properties").path("value").asString("");
                    state.putConfiguration(serverName, cfgName, value);
                    yield Response.status(200).entity(configurationResponse(serverName, cfgName, value)).build();
                } catch (Exception e) {
                    yield badRequest("Invalid configuration body: " + e.getMessage());
                }
            }
            case "GET" -> {
                String value = state.getConfiguration(serverName, cfgName).orElse("");
                yield Response.ok(configurationResponse(serverName, cfgName, value)).build();
            }
            default -> methodNotAllowed();
        };
    }

    private Response handleConfigurationList(AzureRequest request, String serverName) {
        if (server(request, serverName).isEmpty())
            return notFound("Server '" + serverName + "' not found");
        List<Map<String, Object>> value = state.listConfigurations(serverName).entrySet().stream()
            .map(e -> configurationResponse(serverName, e.getKey(), e.getValue()))
            .toList();
        return Response.ok(Map.of("value", value)).build();
    }

    /**
     * {@code AzureADAdministrators_*} (2023-12-30): a PUT answers 201, or 200 when it replaces the administrator,
     * which is complete at once; a GET 200; a DELETE 204, whether or not there was one. Metadata only: the
     * administrator cannot sign in to the MySQL container.
     */
    private Response handleAdministrator(String method, AzureRequest request, String serverName, String name) {
        Optional<MySqlState.ServerEntry> server = server(request, serverName);
        if (server.isEmpty()) {
            return notFound("Server '" + serverName + "' not found");
        }
        if (!ADMINISTRATOR_NAME.equalsIgnoreCase(name)) {
            return "PUT".equals(method)
                ? badRequest("The administrator name must be '" + ADMINISTRATOR_NAME + "'")
                : notFound("Administrator '" + name + "' not found");
        }
        return switch (method) {
            case "PUT" -> putAdministrator(request, server.get());
            case "GET" -> Optional.ofNullable(server.get().administrator())
                .map(administrator -> Response.ok(administratorResponse(administrator, server.get())).build())
                .orElse(notFound("Administrator '" + name + "' not found"));
            case "DELETE" -> {
                state.removeAdministrator(MySqlState.serverId(server.get()));
                yield Response.status(204).build();
            }
            default -> methodNotAllowed();
        };
    }

    private Response putAdministrator(AzureRequest request, MySqlState.ServerEntry server) {
        JsonNode props;
        try {
            props = mapper.readTree(request.bodyStream()).path("properties");
        } catch (RuntimeException e) {
            return badRequest("Invalid administrator body: " + e.getMessage());
        }
        if (!props.isObject()) {
            return badRequest("The administrator body must have a 'properties' object");
        }
        for (String member : ADMINISTRATOR_MEMBERS) {
            if (props.path(member).isContainer()) {
                return badRequest("The administrator property '" + member + "' must be a string");
            }
        }
        MySqlState.AdministratorEntry administrator = new MySqlState.AdministratorEntry(
            props.path("administratorType").asString(null), props.path("login").asString(null),
            props.path("sid").asString(null), props.path("tenantId").asString(null),
            props.path("identityResourceId").asString(null));
        Optional<MySqlState.ServerEntry> before = state.putAdministrator(MySqlState.serverId(server), administrator);
        if (before.isEmpty()) {
            return notFound("Server '" + server.serverName() + "' not found");
        }
        return Response.status(before.get().administrator() == null ? 201 : 200)
            .entity(administratorResponse(administrator, server)).build();
    }

    private Response handleAdministratorList(String method, AzureRequest request, String serverName) {
        Optional<MySqlState.ServerEntry> server = server(request, serverName);
        if (server.isEmpty()) {
            return notFound("Server '" + serverName + "' not found");
        }
        if (!"GET".equals(method)) {
            return methodNotAllowed();
        }
        List<Map<String, Object>> value = Optional.ofNullable(server.get().administrator()).stream()
            .map(administrator -> administratorResponse(administrator, server.get()))
            .toList();
        return Response.ok(Map.of("value", value)).build();
    }

    // ── Convenience /connect ──────────────────────────────────────────────────

    /**
     * Restarts the sidecar for a server whose container is gone — after an emulator restart,
     * {@code loadFromStore} rebuilds persisted entries with {@code containerId=null}. Servers
     * with a live container pass through untouched. Callers skip this in mocked mode.
     */
    private MySqlState.ServerEntry ensureStarted(MySqlState.ServerEntry entry) {
        if (entry.containerId() != null) {
            return entry;
        }
        Object lock = startLocks.computeIfAbsent(entry.serverName().toLowerCase(), k -> new Object());
        synchronized (lock) {
            Optional<MySqlState.ServerEntry> found = state.getServer(MySqlState.serverId(entry));
            if (found.isEmpty()) {
                // Deleted since the caller read it: starting a container would bring it back.
                return entry;
            }
            MySqlState.ServerEntry current = found.get();
            if (current.containerId() != null) {
                return current;
            }
            MySqlState.ServerEntry started = serverManager.startServer(current);
            // Replayed before the container is attached: a reader that sees a container id takes the early return
            // above without this lock, so the id is published only once the saved databases exist in it.
            replayDatabases(started);
            Optional<MySqlState.ServerEntry> attached = state.attachContainer(started);
            if (attached.isEmpty()) {
                // Deleted while its container started, which delete does not wait for.
                stopQuietly(started);
                return entry;
            }
            return attached.get();
        }
    }

    private Response handleServerConnect(AzureRequest request, String serverName) {
        Optional<MySqlState.ServerEntry> found = server(request, serverName);
        if (found.isEmpty()) {
            return notFound("Server '" + serverName + "' not found");
        }
        MySqlState.ServerEntry entry = found.get();
        if (!config.services().mysql().mocked()) {
            try {
                entry = ensureStarted(entry);
            } catch (Exception e) {
                LOG.errorf(e, "Failed to restart MySQL container for server=%s", serverName);
                return Response.status(500)
                    .entity(Map.of("error", "ContainerStartFailed", "message", String.valueOf(e.getMessage())))
                    .build();
            }
        }
        MySqlConnectionInfo info = MySqlConnectionInfo.of(
            entry.fullyQualifiedDomainName(), entry.hostPort(),
            entry.administratorLogin(), entry.administratorLoginPassword(), null);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("server", entry.serverName());
        resp.put("host", info.host());
        resp.put("port", info.port());
        resp.put("jdbcUrl", info.jdbcUrl());
        resp.put("uri", info.uri());
        resp.put("mysql", info.mysql());
        resp.put("dotNet", info.dotNet());
        return Response.ok(resp).build();
    }

    // ── Response builders ─────────────────────────────────────────────────────

    private Map<String, Object> serverResponse(MySqlState.ServerEntry s) {
        boolean ready = config.services().mysql().mocked() || s.containerId() != null;

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("administratorLogin", s.administratorLogin());
        props.put("version", s.version());
        props.put("fullyQualifiedDomainName", s.fullyQualifiedDomainName());
        props.put("state", ready ? "Ready" : "Creating");
        props.put("provisioningState", ready ? "Succeeded" : "Creating");
        props.put("storage", s.settings().storage().response(s.storageSizeGB()));
        props.put("backup", s.settings().backup().response(s.createdAt()));
        props.put("highAvailability", s.settings().highAvailability().response());
        props.put("maintenanceWindow", s.settings().maintenanceWindow().response());
        props.put("replicationRole", s.settings().replicationRole());
        props.put("network", Map.of("publicNetworkAccess", "Enabled"));
        if (s.hostPort() > 0) props.put("localPort", s.hostPort());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", s.armId());
        resp.put("name", s.serverName());
        resp.put("type", TYPE);
        resp.put("location", s.location());
        resp.put("sku", Map.of("name", s.skuName(), "tier", s.skuTier()));
        if (!s.tags().isEmpty()) resp.put("tags", s.tags());
        resp.put("properties", props);
        return resp;
    }

    private Map<String, Object> databaseResponse(MySqlState.DatabaseEntry db,
                                                  MySqlState.ServerEntry server) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", server.armId() + "/databases/" + db.databaseName());
        resp.put("name", db.databaseName());
        resp.put("type", "Microsoft.DBforMySQL/flexibleServers/databases");
        resp.put("properties", Map.of(
            "charset", db.charset(),
            "collation", db.collation()));
        return resp;
    }

    private Map<String, Object> firewallRuleResponse(MySqlState.FirewallRule rule, String serverName) {
        Optional<MySqlState.ServerEntry> s = state.getServer(serverName);
        String armId = s.map(e -> e.armId() + "/firewallRules/" + rule.name())
            .orElse("/providers/Microsoft.DBforMySQL/flexibleServers/" + serverName
                + "/firewallRules/" + rule.name());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", armId);
        resp.put("name", rule.name());
        resp.put("type", "Microsoft.DBforMySQL/flexibleServers/firewallRules");
        resp.put("properties", Map.of(
            "startIpAddress", rule.startIpAddress(),
            "endIpAddress", rule.endIpAddress()));
        return resp;
    }

    private Map<String, Object> configurationResponse(String serverName, String cfgName, String value) {
        Optional<MySqlState.ServerEntry> s = state.getServer(serverName);
        String armId = s.map(e -> e.armId() + "/configurations/" + cfgName)
            .orElse("/providers/Microsoft.DBforMySQL/flexibleServers/" + serverName
                + "/configurations/" + cfgName);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", armId);
        resp.put("name", cfgName);
        resp.put("type", "Microsoft.DBforMySQL/flexibleServers/configurations");
        resp.put("properties", Map.of(
            "value", value,
            "source", "user-override"));
        return resp;
    }

    private static Map<String, Object> administratorResponse(MySqlState.AdministratorEntry administrator,
                                                             MySqlState.ServerEntry server) {
        Map<String, Object> props = new LinkedHashMap<>();
        putIfPresent(props, "administratorType", administrator.administratorType());
        putIfPresent(props, "login", administrator.login());
        putIfPresent(props, "sid", administrator.sid());
        putIfPresent(props, "tenantId", administrator.tenantId());
        putIfPresent(props, "identityResourceId", administrator.identityResourceId());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", server.armId() + "/administrators/" + ADMINISTRATOR_NAME);
        resp.put("name", ADMINISTRATOR_NAME);
        resp.put("type", "Microsoft.DBforMySQL/flexibleServers/administrators");
        resp.put("properties", props);
        return resp;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    // ── Parsing helpers ───────────────────────────────────────────────────────

    private static String extractMysqlPath(String fullPath) {
        if (fullPath == null) return "";
        return ArmPaths.afterProvider(fullPath, NAMESPACE, fullPath);
    }

    private static String extractSubscriptionId(String fullPath) {
        if (fullPath == null) return "default";
        String[] parts = fullPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("subscriptions".equalsIgnoreCase(parts[i])) return parts[i + 1];
        }
        return "default";
    }

    private static String extractResourceGroup(String fullPath) {
        if (fullPath == null) return "default";
        String[] parts = fullPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("resourcegroups".equalsIgnoreCase(parts[i])) return parts[i + 1];
        }
        return "default";
    }

    private static String segment(String path, int index) {
        String[] parts = path.split("/");
        return index < parts.length ? parts[index] : "";
    }

    private static Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isObject()) {
            tagsNode.properties().iterator().forEachRemaining(e -> tags.put(e.getKey(), e.getValue().asString()));
        }
        return tags;
    }

    private JsonNode readBody(InputStream stream) {
        try {
            if (stream == null || stream.available() == 0) return mapper.createObjectNode();
            return mapper.readTree(stream);
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    // ── Standard error responses ──────────────────────────────────────────────


    private void stopQuietly(MySqlState.ServerEntry entry) {
        try {
            serverManager.stopServer(entry);
        } catch (Exception e) {
            LOG.warnf(e, "Error stopping MySQL container for server %s", entry.serverName());
        }
    }

    /**
     * The server a path addresses. An ARM path reaches the server stored under its own id, so a server of that name
     * in another subscription or resource group is not found; a subscription-level path names no resource group and
     * owns nothing ({@link ArmScope}). The account path ({@code /{account}-mysql/...}) has no scope and finds the
     * server by its name alone, which is unique.
     */
    private Optional<MySqlState.ServerEntry> server(AzureRequest request, String serverName) {
        Optional<ArmScope> scope = scope(request);
        if (scope.isEmpty()) {
            return state.getServer(serverName);
        }
        if (scope.get().resourceGroup() == null) {
            return Optional.empty();
        }
        return state.getServer(MySqlState.serverId(scope.get().subscription(), scope.get().resourceGroup(),
            serverName));
    }

    /**
     * A create answered 2xx: the name is kept in the {@link GlobalNameRegistry}. The gate's {@code GlobalNameRule}
     * commits it too for an ARM create; this also covers the creates outside the gate (the account path, and a
     * path with no resource group), so the registry knows every stored server.
     */
    private Response created(AzureRequest request, MySqlState.ServerEntry entry) {
        names.commit(cloud(request), CloudSuffix.MYSQL, entry.serverName(), MySqlState.serverId(entry));
        return Response.status(201).entity(serverResponse(entry)).build();
    }

    /**
     * A create that found the name held by a server this path cannot reach: the type's own conflict for a create in
     * a resource group, and a 404 for a path that names none, which creates nothing of its own.
     */
    private static Response nameTaken(AzureRequest request, String serverName) {
        if (scope(request).filter(armScope -> armScope.resourceGroup() == null).isPresent()) {
            return notFound("Server '" + serverName + "' not found");
        }
        GlobalName global = MySqlArmSurface.SERVER_DNS_NAME;
        return ArmErrors.error(global.conflictStatus(), global.conflictCode(),
            String.format(global.conflictMessage(), serverName));
    }

    /** The subscription and resource group of an ARM path; empty for the account path. */
    private static Optional<ArmScope> scope(AzureRequest request) {
        return ArmScope.of(request.resourcePath());
    }

    private static CloudProfile cloud(AzureRequest request) {
        return request.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD)
            : request.scope().cloud();
    }

    private static Response notFound(String message) {
        return Response.status(404).entity(Map.of(
            "error", Map.of("code", "ResourceNotFound", "message", message))).build();
    }

    private static Response badRequest(String message) {
        return Response.status(400).entity(Map.of(
            "error", Map.of("code", "InvalidRequest", "message", message))).build();
    }

    private static Response methodNotAllowed() {
        return Response.status(405).entity(Map.of("error", "Method not allowed")).build();
    }

    private static Response serviceDisabled() {
        return Response.status(503).entity(Map.of(
            "error", Map.of("code", "ServiceDisabled",
                "message", "Azure Database for MySQL service is disabled on this emulator."))).build();
    }

    public void clear() {
        state.listServers().forEach(entry -> {
            try { serverManager.stopServer(entry); } catch (Exception e) {
                LOG.warnf(e, "Error stopping MySQL container during reset: server=%s", entry.serverName());
            }
        });
        state.clear();
        startLocks.clear();
    }

    // ── ResourceIndexContributor ────────────────────────────────────────────────

    @Override
    public boolean indexEnabled() {
        return config.services().mysql().enabled();
    }

    @Override
    public List<Map<String, Object>> listRgResources(String sub, String rg) {
        return indexEntries(state.listServersByResourceGroup(sub, rg));
    }

    @Override
    public List<Map<String, Object>> listSubscriptionResources(String sub) {
        return indexEntries(state.listServersBySubscription(sub));
    }

    private static List<Map<String, Object>> indexEntries(List<MySqlState.ServerEntry> servers) {
        return servers.stream()
                .map(server -> ArmResources.indexEntry(server.armId(), server.serverName(), TYPE,
                        server.location(), server.tags()))
                .toList();
    }

    // ── GlobalNameSource ────────────────────────────────────────────────────────

    @Override
    public List<Claim> globalNames() {
        return state.listServers().stream()
                .map(server -> new Claim(CloudSuffix.MYSQL, server.serverName(), MySqlState.serverId(server)))
                .toList();
    }

    @Override
    public boolean holds(CloudSuffix suffix, String name, ArmResourceId owner) {
        return suffix == CloudSuffix.MYSQL
            && state.getServer(owner).filter(server -> name.equalsIgnoreCase(server.serverName())).isPresent();
    }
}
