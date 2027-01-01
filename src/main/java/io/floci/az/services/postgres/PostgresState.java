package io.floci.az.services.postgres;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmScope;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * State store for the Azure Database for PostgreSQL (Flexible Server) emulator.
 *
 * <p>Tracks logical flexible servers and their child resources (databases, firewall rules, server configurations),
 * which live inside their server's record. Servers are kept in an {@link ArmResourceStore} over the {@code postgres}
 * backend, keyed by canonical resource id, so persistence follows {@code FLOCI_AZ_STORAGE_SERVICES_POSTGRES_MODE}.
 * Before the store, servers were kept under their lowercased name alone; those entries are still read and move to
 * their canonical key on their next write.
 *
 * <p>A server name is a global DNS name, so the state holds one server per name, and a lookup by name alone (the
 * account path, {@code /{account}-postgres/...}) finds at most one. That lookup goes through an in-memory index of
 * name to id, built from the store at startup and kept in step by every write and delete, so it reads one server
 * rather than decoding them all.
 *
 * <p>Container runtime state ({@code containerId}, {@code hostPort}, {@code host}) is never persisted: it is kept in
 * memory beside the store, so after a restart a server reads back without a container, which restarts on first use.
 *
 * <p>Mirrors {@code SqlState}; all public methods are thread-safe via {@code synchronized}.
 */
@ApplicationScoped
public class PostgresState {

    private static final Logger LOG = Logger.getLogger(PostgresState.class);

    private static final String TYPE = "Microsoft.DBforPostgreSQL/flexibleServers";

    /** A server's container, as {@link ServerEntry} carries it at runtime. */
    private record Runtime(String containerId, int hostPort, String host) {
        static final Runtime NONE = new Runtime(null, 0, "localhost");
    }

    /** Every server, keyed by canonical id; legacy entries are keyed by lowercased name (no {@code /}). */
    private final ArmResourceStore<ServerEntry> store;

    /** The container of each server started in this run, by canonical id. */
    private final Map<String, Runtime> runtime = new ConcurrentHashMap<>();

    /** The id of each stored server, by lowercased name; legacy entries included. */
    private final Map<String, ArmResourceId> idsByName = new HashMap<>();

    @Inject
    public PostgresState(StorageFactory factory) {
        this.store = ArmResourceStore.create(factory, "postgres", ServerEntry.class, ServerEntry::armId,
            key -> !key.contains("/"));
        int restored = reindex();
        if (restored > 0) {
            LOG.infov("Restored {0} PostgreSQL server(s) from storage (containers will restart on next request)",
                restored);
        }
    }

    /** The id of the server {@code serverName} in {@code sub}/{@code rg}. */
    public static ArmResourceId serverId(String sub, String rg, String serverName) {
        return ArmResourceId.parse("/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/" + TYPE + "/"
            + serverName).orElseThrow();
    }

    /** The id of {@code entry}. */
    public static ArmResourceId serverId(ServerEntry entry) {
        return ArmResourceId.parse(entry.armId()).orElseThrow();
    }

    // ── Servers ───────────────────────────────────────────────────────────────

    public synchronized boolean serverExists(String serverName) {
        return getServer(serverName).isPresent();
    }

    public synchronized void putServer(ServerEntry entry) {
        write(entry);
    }

    /**
     * Stores a new server unless its name is already taken, in any scope; false when a concurrent create claimed it
     * first.
     */
    public synchronized boolean claimServer(ServerEntry entry) {
        if (getServer(entry.serverName()).isPresent()) {
            return false;
        }
        write(entry);
        return true;
    }

    /**
     * Records a started container on the stored server, while that server is still the one {@code started}
     * was built from. Only the container fields are taken from {@code started}, so an update made while the
     * container started is kept. Empty once that server was deleted, or deleted and claimed again.
     */
    public synchronized Optional<ServerEntry> attachContainer(ServerEntry started) {
        Optional<ServerEntry> current = getServer(serverId(started));
        if (current.isEmpty() || !current.get().createdAt().equals(started.createdAt())) {
            return Optional.empty();
        }
        ServerEntry attached = current.get().withContainer(started.containerId(), started.hostPort(), started.host());
        write(attached);
        return Optional.of(attached);
    }

    /**
     * Stores the server fields of {@code updated} while the stored server is still the one {@code expected} was
     * read from. False once that server was deleted, or deleted and claimed again, so an update never writes a
     * server back. The container and the child resources are the stored ones: a database, firewall rule or
     * configuration written since {@code expected} was read is kept.
     */
    public synchronized boolean replaceServer(ServerEntry expected, ServerEntry updated) {
        Optional<ServerEntry> current = getServer(serverId(expected));
        if (current.isEmpty() || !current.get().createdAt().equals(expected.createdAt())) {
            return false;
        }
        write(updated.withChildrenOf(current.get()));
        return true;
    }

    /**
     * Removes a server this request claimed, but only while the stored entry is still that claim. A failed
     * create must not remove a server another subscription claimed after this one was deleted.
     */
    public synchronized void releaseClaim(ServerEntry claimed) {
        ArmResourceId id = serverId(claimed);
        Optional<ServerEntry> current = getServer(id);
        if (current.isPresent() && current.get().createdAt().equals(claimed.createdAt())) {
            delete(id);
        }
    }

    /** The server of this name, in whichever scope owns it. */
    public synchronized Optional<ServerEntry> getServer(String serverName) {
        if (serverName == null) {
            return Optional.empty();
        }
        ArmResourceId id = idsByName.get(key(serverName));
        return id == null ? Optional.empty() : getServer(id);
    }

    /** The server {@code id} names; empty for a server of that name in another scope. */
    public synchronized Optional<ServerEntry> getServer(ArmResourceId id) {
        return store.get(id).map(stored -> withRuntime(stored.value()));
    }

    public synchronized boolean removeServer(String serverName) {
        return getServer(serverName).map(server -> delete(serverId(server))).orElse(false);
    }

    /** Removes the server {@code id} names; false when there is none. */
    public synchronized boolean removeServer(ArmResourceId id) {
        return delete(id);
    }

    public synchronized List<ServerEntry> listServers() {
        return store.all().stream().map(stored -> withRuntime(stored.value())).toList();
    }

    public synchronized List<ServerEntry> listServersBySubscription(String subscriptionId) {
        return list(new ArmScope(subscriptionId, null));
    }

    public synchronized List<ServerEntry> listServersByResourceGroup(String subscriptionId,
                                                                     String resourceGroup) {
        return list(new ArmScope(subscriptionId, resourceGroup));
    }

    // ── Databases ─────────────────────────────────────────────────────────────

    public synchronized boolean databaseExists(String serverName, String dbName) {
        return getServer(serverName)
            .map(s -> s.databases().containsKey(key(dbName)))
            .orElse(false);
    }

    public synchronized void putDatabase(String serverName, DatabaseEntry db) {
        getServer(serverName).ifPresent(s -> {
            s.databases().put(key(db.databaseName()), db);
            write(s);
        });
    }

    public synchronized Optional<DatabaseEntry> getDatabase(String serverName, String dbName) {
        return getServer(serverName)
            .map(s -> s.databases().get(key(dbName)));
    }

    public synchronized boolean removeDatabase(String serverName, String dbName) {
        return getServer(serverName).map(s -> {
            boolean removed = s.databases().remove(key(dbName)) != null;
            if (removed) {
                write(s);
            }
            return removed;
        }).orElse(false);
    }

    public synchronized List<DatabaseEntry> listDatabases(String serverName) {
        return getServer(serverName)
            .map(s -> List.copyOf(s.databases().values()))
            .orElse(List.of());
    }

    // ── Firewall rules ────────────────────────────────────────────────────────

    public synchronized void putFirewallRule(String serverName, FirewallRule rule) {
        getServer(serverName).ifPresent(s -> {
            s.firewallRules().put(key(rule.name()), rule);
            write(s);
        });
    }

    public synchronized Optional<FirewallRule> getFirewallRule(String serverName, String ruleName) {
        return getServer(serverName)
            .map(s -> s.firewallRules().get(key(ruleName)));
    }

    public synchronized boolean removeFirewallRule(String serverName, String ruleName) {
        return getServer(serverName).map(s -> {
            boolean removed = s.firewallRules().remove(key(ruleName)) != null;
            if (removed) {
                write(s);
            }
            return removed;
        }).orElse(false);
    }

    public synchronized List<FirewallRule> listFirewallRules(String serverName) {
        return getServer(serverName)
            .map(s -> List.copyOf(s.firewallRules().values()))
            .orElse(List.of());
    }

    // ── Microsoft Entra administrators ────────────────────────────────────────

    public synchronized void putAdministrator(String serverName, AdministratorEntry admin) {
        getServer(serverName).ifPresent(s -> {
            s.administrators().put(key(admin.objectId()), admin);
            write(s);
        });
    }

    public synchronized Optional<AdministratorEntry> getAdministrator(String serverName, String objectId) {
        return getServer(serverName)
            .map(s -> s.administrators().get(key(objectId)));
    }

    public synchronized boolean removeAdministrator(String serverName, String objectId) {
        return getServer(serverName).map(s -> {
            boolean removed = s.administrators().remove(key(objectId)) != null;
            if (removed) {
                write(s);
            }
            return removed;
        }).orElse(false);
    }

    public synchronized List<AdministratorEntry> listAdministrators(String serverName) {
        return getServer(serverName)
            .map(s -> List.copyOf(s.administrators().values()))
            .orElse(List.of());
    }

    // ── Server configurations ──────────────────────────────────────────────────

    public synchronized void putConfiguration(String serverName, String name, String value) {
        getServer(serverName).ifPresent(s -> {
            s.configurations().put(key(name), value);
            write(s);
        });
    }

    public synchronized Optional<String> getConfiguration(String serverName, String name) {
        return getServer(serverName)
            .map(s -> s.configurations().get(key(name)));
    }

    public synchronized Map<String, String> listConfigurations(String serverName) {
        return getServer(serverName)
            .map(s -> Map.copyOf(s.configurations()))
            .orElse(Map.of());
    }

    // ── Reset ─────────────────────────────────────────────────────────────────

    /**
     * Removes all servers (and their child resources) from the store and forgets their containers.
     * Callers are responsible for stopping running containers beforehand.
     */
    public synchronized void clear() {
        store.clear();
        runtime.clear();
        idsByName.clear();
    }

    // ── Store helpers ─────────────────────────────────────────────────────────

    private List<ServerEntry> list(ArmScope scope) {
        return store.list(scope).stream().map(stored -> withRuntime(stored.value())).toList();
    }

    /** Persists {@code entry} without its container, which is kept in memory only. */
    private void write(ServerEntry entry) {
        String key = serverId(entry).canonicalKey();
        runtime.put(key, new Runtime(entry.containerId(), entry.hostPort(), entry.host()));
        store.put(entry.withContainer(Runtime.NONE.containerId(), Runtime.NONE.hostPort(), Runtime.NONE.host()));
        idsByName.put(key(entry.serverName()), serverId(entry));
    }

    private boolean delete(ArmResourceId id) {
        runtime.remove(id.canonicalKey());
        Optional<ArmResourceStore.Stored<ServerEntry>> removed = store.delete(id);
        removed.ifPresent(stored -> {
            String name = key(stored.value().serverName());
            ArmResourceId indexed = idsByName.get(name);
            if (indexed != null && indexed.canonicalKey().equals(id.canonicalKey())) {
                idsByName.remove(name);
            }
        });
        return removed.isPresent();
    }

    /** Rebuilds the name index from the store; the number of servers stored. */
    private int reindex() {
        idsByName.clear();
        List<ArmResourceStore.Stored<ServerEntry>> stored = store.all();
        for (ArmResourceStore.Stored<ServerEntry> server : stored) {
            idsByName.putIfAbsent(key(server.value().serverName()), server.id());
        }
        return stored.size();
    }

    /**
     * {@code stored} with this run's container, and its child maps mutable: a stored record, and one written before
     * the store, can carry a container from an earlier run, which never survives a restart.
     */
    private ServerEntry withRuntime(ServerEntry stored) {
        Runtime container = runtime.getOrDefault(serverId(stored).canonicalKey(), Runtime.NONE);
        return new ServerEntry(
            stored.serverName(), stored.subscriptionId(), stored.resourceGroupName(),
            stored.location(), stored.version(), stored.administratorLogin(), stored.administratorLoginPassword(),
            stored.skuName(), stored.skuTier(), stored.storageSizeGB(),
            container.containerId(), container.hostPort(), container.host(),
            new LinkedHashMap<>(stored.tags() != null ? stored.tags() : Map.of()),
            new ConcurrentHashMap<>(stored.databases() != null ? stored.databases() : Map.of()),
            new ConcurrentHashMap<>(stored.firewallRules() != null ? stored.firewallRules() : Map.of()),
            new ConcurrentHashMap<>(stored.configurations() != null ? stored.configurations() : Map.of()),
            stored.createdAt(),
            stored.authConfig(),
            new ConcurrentHashMap<>(stored.administrators()),
            stored.generatedLogin(),
            stored.network());
    }

    // ── Key helper ───────────────────────────────────────────────────────────

    private static String key(String name) {
        return name == null ? "" : name.toLowerCase();
    }

    // ── Nested types ──────────────────────────────────────────────────────────

    /**
     * Represents a logical PostgreSQL flexible server (maps 1-to-1 with a Docker container).
     * <p>{@code containerId} and {@code hostPort} are runtime-only and are never restored
     * from persistent storage.
     */
    @RegisterForReflection
    public record ServerEntry(
            String serverName,
            String subscriptionId,
            String resourceGroupName,
            String location,
            String version,
            String administratorLogin,
            String administratorLoginPassword,   // stored, never returned in GET responses
            String skuName,
            String skuTier,
            int storageSizeGB,
            String containerId,                   // null until container starts; not persisted
            int hostPort,                         // 0 until container starts; not persisted
            String host,                          // reachable host: "localhost" or the container name on a shared Docker network; not persisted
            Map<String, String> tags,
            Map<String, DatabaseEntry> databases,
            Map<String, FirewallRule> firewallRules,
            Map<String, String> configurations,
            Instant createdAt,
            AuthConfig authConfig,                // null when the create named none: Azure's defaults apply
            Map<String, AdministratorEntry> administrators,
            // administratorLogin is the superuser floci-az generated for an Entra-only create: no password login
            // has been set yet, so the first update that enables password sign-in sets one. A record stored
            // before this field existed reads false, a login the client chose.
            boolean generatedLogin,
            Network network                       // null when the create named none: public access, no VNet
    ) {
        /** A record stored before administrators existed reads none. */
        public ServerEntry {
            administrators = administrators != null ? administrators : new ConcurrentHashMap<>();
        }

        /** A server with no authentication settings and no Microsoft Entra administrators. */
        public ServerEntry(String serverName, String subscriptionId, String resourceGroupName, String location,
                           String version, String administratorLogin, String administratorLoginPassword,
                           String skuName, String skuTier, int storageSizeGB, String containerId, int hostPort,
                           String host, Map<String, String> tags, Map<String, DatabaseEntry> databases,
                           Map<String, FirewallRule> firewallRules, Map<String, String> configurations,
                           Instant createdAt) {
            this(serverName, subscriptionId, resourceGroupName, location, version, administratorLogin,
                administratorLoginPassword, skuName, skuTier, storageSizeGB, containerId, hostPort, host, tags,
                databases, firewallRules, configurations, createdAt, null, new ConcurrentHashMap<>(), false, null);
        }

        /** Whether password sign-in is off, so Azure returns no {@code administratorLogin}. */
        public boolean passwordAuthDisabled() {
            return authConfig != null && "Disabled".equalsIgnoreCase(authConfig.passwordAuth());
        }

        public String armId() {
            return String.format(
                "/subscriptions/%s/resourceGroups/%s/providers/Microsoft.DBforPostgreSQL/flexibleServers/%s",
                subscriptionId, resourceGroupName, serverName);
        }

        public ServerEntry withContainer(String id, int port, String reachableHost) {
            return new ServerEntry(serverName, subscriptionId, resourceGroupName,
                location, version, administratorLogin, administratorLoginPassword,
                skuName, skuTier, storageSizeGB,
                id, port, reachableHost, tags, databases, firewallRules, configurations, createdAt,
                authConfig, administrators, generatedLogin, network);
        }

        /** This server's own fields over the container and child resources of {@code stored}. */
        public ServerEntry withChildrenOf(ServerEntry stored) {
            return new ServerEntry(serverName, subscriptionId, resourceGroupName,
                location, version, administratorLogin, administratorLoginPassword,
                skuName, skuTier, storageSizeGB,
                stored.containerId(), stored.hostPort(), stored.host(), tags,
                stored.databases(), stored.firewallRules(), stored.configurations(), createdAt,
                authConfig, stored.administrators(), generatedLogin, network);
        }

        /**
         * The host an application uses to reach the data plane. Azure would expose
         * {@code {name}.postgres.database.azure.com}, which does not resolve locally; floci-az
         * returns the actually-reachable host instead — {@code localhost} for host networking,
         * or the container name when floci-az runs inside Docker on a shared network, where a
         * server with TLS on answers to the Azure name too and reports that. The live
         * port is exposed separately (see the convenience {@code /connect} endpoint).
         */
        public String fullyQualifiedDomainName() {
            return host != null && !host.isBlank() ? host : "localhost";
        }
    }

    /** Represents a database inside a logical flexible server. */
    @RegisterForReflection
    public record DatabaseEntry(
            String databaseName,
            String serverName,
            String charset,
            String collation,
            Instant createdAt
    ) {
        public static DatabaseEntry create(String dbName, String serverName,
                                           String charset, String collation) {
            return new DatabaseEntry(
                dbName, serverName,
                charset   != null && !charset.isBlank()   ? charset   : "UTF8",
                collation != null && !collation.isBlank() ? collation : "en_US.utf8",
                Instant.now());
        }
    }

    /**
     * A server's {@code properties.authConfig}: {@code activeDirectoryAuth} and {@code passwordAuth} as the
     * {@code Enabled}/{@code Disabled} values the request named, and the Entra tenant.
     */
    @RegisterForReflection
    public record AuthConfig(String activeDirectoryAuth, String passwordAuth, String tenantId) {}

    /**
     * A server's {@code properties.network} (2025-08-01): the delegated subnet and private DNS zone of a VNet-integrated
     * server, and whether public access is on. All three are writable and stored as sent.
     */
    @RegisterForReflection
    public record Network(String delegatedSubnetResourceId, String privateDnsZoneArmResourceId,
                          String publicNetworkAccess) {}

    /** A Microsoft Entra administrator, {@code administrators/{objectId}}. */
    @RegisterForReflection
    public record AdministratorEntry(String objectId, String principalName, String principalType, String tenantId) {}

    /**
     * Represents a server-level firewall rule.
     * Rules are stored for API compliance but not enforced — all IPs are allowed in dev mode.
     */
    @RegisterForReflection
    public record FirewallRule(
            String name,
            String startIpAddress,
            String endIpAddress
    ) {}
}
