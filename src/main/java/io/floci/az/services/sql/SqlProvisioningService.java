package io.floci.az.services.sql;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Reconciles desired managed SQL server state outside ARM request threads. */
@ApplicationScoped
public class SqlProvisioningService {

    private static final Logger LOG = Logger.getLogger(SqlProvisioningService.class);
    private static final int WORKER_COUNT = 2;
    private static final int QUEUE_CAPACITY = 64;
    private static final int MAX_TERMINAL_OPERATIONS = 256;
    private static final int LOCK_STRIPES = 64;

    private final SqlState state;
    private final SqlServerManager serverManager;
    private final ExecutorService executor;
    private final Map<String, SqlProvisioningOperation> operations = new ConcurrentHashMap<>();
    private final Map<String, String> activeOperations = new ConcurrentHashMap<>();
    /** Terminal operation ids, oldest first; guarded by itself. */
    private final Deque<String> terminalOrder = new ArrayDeque<>();
    private final Map<String, Future<?>> futures = new ConcurrentHashMap<>();
    /**
     * Striped by server name: a fixed set, so names seen once (deleted servers, requests for missing ones) cost
     * nothing, and no lock is ever removed while a request waits on it. Two servers sharing a stripe only wait for
     * each other's database writes.
     */
    private final Object[] serverLocks = newLocks(LOCK_STRIPES);

    @Inject
    public SqlProvisioningService(SqlState state, SqlServerManager serverManager) {
        this(state, serverManager, newExecutor());
    }

    SqlProvisioningService(SqlState state, SqlServerManager serverManager, ExecutorService executor) {
        this.state = state;
        this.serverManager = serverManager;
        this.executor = executor;
    }

    public synchronized SqlProvisioningOperation begin(SqlState.SqlServerEntry desired) {
        Optional<SqlProvisioningOperation> active = activeOperation(desired.serverName());
        if (active.isPresent()) {
            return active.get();
        }

        String operationId = UUID.randomUUID().toString();
        SqlProvisioningOperation operation = SqlProvisioningOperation.inProgress(
            operationId, desired.serverName(), desired.location(), desired.armId());
        operations.put(operationId, operation);
        activeOperations.put(key(desired.serverName()), operationId);

        try {
            FutureTask<Void> task = new FutureTask<>(() -> {
                provision(operationId, desired);
                return null;
            });
            futures.put(operationId, task);
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            futures.remove(operationId);
            fail(operationId, desired, "ProvisioningQueueFull",
                "SQL provisioning queue is full. Retry the request later.", e);
        }
        return operations.get(operationId);
    }

    public Optional<SqlProvisioningOperation> get(String operationId) {
        return Optional.ofNullable(operations.get(operationId));
    }

    public Optional<SqlProvisioningOperation> activeOperation(String serverName) {
        return Optional.ofNullable(activeOperations.get(key(serverName)))
            .flatMap(this::get);
    }

    public synchronized void cancel(String serverName) {
        String operationId = activeOperations.remove(key(serverName));
        if (operationId == null) {
            return;
        }
        Future<?> future = futures.remove(operationId);
        if (future != null) {
            future.cancel(true);
        }
        finish(operationId, "Canceled", "OperationCanceled", "SQL server provisioning was canceled.");
    }

    public synchronized void clear() {
        List.copyOf(activeOperations.keySet()).forEach(this::cancel);
        synchronized (terminalOrder) {
            terminalOrder.clear();
        }
        operations.clear();
        futures.clear();
    }

    /**
     * The lock a server's database writes share with the end of its provisioning. A database PUT or DELETE checks
     * whether the server runs, changes SQL Server and writes state under it, so none lands between provisioning's
     * last pass over the stored databases and the server turning Ready.
     */
    public Object serverLock(String serverName) {
        return serverLocks[Math.floorMod(key(serverName).hashCode(), serverLocks.length)];
    }

    private static Object[] newLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private void provision(String operationId, SqlState.SqlServerEntry desired) {
        try {
            SqlState.SqlServerEntry ready = serverManager.startServer(desired);
            // Before the server is marked Ready: a /connect that sees it Ready hands out connection strings, and
            // their client must find every stored database already there. This pass runs without the lock, so
            // database writes are not held up while the bulk of the databases are created.
            Map<String, String> created = createStoredDatabases(ready, Map.of(), false);
            boolean superseded;
            synchronized (serverLock(desired.serverName())) {
                synchronized (this) {
                    superseded = !isActive(operationId, desired.serverName())
                        || state.getServer(desired.serverName()).isEmpty();
                    if (!superseded) {
                        // The database writes made while the first pass ran found the server not Ready and only
                        // changed state: settle them before the server turns Ready.
                        dropDeletedDatabases(ready, created);
                        createStoredDatabases(ready, created, true);
                        // Only the container is taken from the start: the children and fields stored now are kept.
                        superseded = state.attachContainer(ready).isEmpty();
                    }
                    if (!superseded) {
                        state.putDatabase(desired.serverName(),
                            SqlState.SqlDatabaseEntry.master(desired.serverName()));
                        complete(operationId, "Succeeded", null, null);
                    }
                }
            }
            if (superseded) {
                stopSupersededServer(operationId, ready);
            }
        } catch (SqlServerManager.SqlStartupException e) {
            fail(operationId, desired, e.code(), e.getMessage(), e);
        } catch (Exception e) {
            fail(operationId, desired, "ContainerStartFailed", e.getMessage(), e);
        } finally {
            futures.remove(operationId);
        }
    }

    /**
     * Creates, in the server that just started, the databases its state holds and {@code alreadyCreated} does not:
     * those PUT while it was starting, and a restored server's, whose container comes back empty. Returns every
     * database created so far, by lowercase name, with the spelling it was created under.
     *
     * <p>The server itself is up, so a database SQL Server refuses does not fail it. On the last pass, which holds
     * the server's lock, its record is removed instead, as a PUT the server refuses stores none: ARM never lists a
     * database that does not exist. The first pass only leaves it to the last one to retry.
     */
    private Map<String, String> createStoredDatabases(SqlState.SqlServerEntry started,
                                                      Map<String, String> alreadyCreated, boolean lastPass) {
        Map<String, String> created = new HashMap<>(alreadyCreated);
        state.getServer(started.serverName()).ifPresent(current -> {
            for (SqlState.SqlDatabaseEntry database : List.copyOf(current.databases().values())) {
                String name = database.databaseName();
                if (created.containsKey(key(name))) {
                    continue;
                }
                try {
                    serverManager.createDatabase(started, name);
                    created.put(key(name), name);
                } catch (RuntimeException e) {
                    if (lastPass) {
                        state.removeDatabase(started.serverName(), name);
                        LOG.errorf(e, "Could not create database %s on SQL server %s; its record is removed",
                            name, started.serverName());
                    } else {
                        LOG.warnf(e, "Could not create database %s on SQL server %s; retrying before Ready",
                            name, started.serverName());
                    }
                }
            }
        });
        return created;
    }

    /** Drops the databases the first pass created whose record a DELETE removed while it ran. */
    private void dropDeletedDatabases(SqlState.SqlServerEntry started, Map<String, String> created) {
        for (Map.Entry<String, String> database : Map.copyOf(created).entrySet()) {
            if (state.databaseExists(started.serverName(), database.getValue())) {
                continue;
            }
            created.remove(database.getKey());
            try {
                serverManager.dropDatabase(started, database.getValue());
            } catch (RuntimeException e) {
                LOG.errorf(e, "Could not drop database %s, deleted while SQL server %s started",
                    database.getValue(), started.serverName());
            }
        }
    }

    private void stopSupersededServer(
            String operationId, SqlState.SqlServerEntry server) {
        try {
            serverManager.stopServer(server);
        } catch (Exception e) {
            LOG.errorf(e,
                "Failed to clean up superseded SQL Server container: server=%s operation=%s",
                server.serverName(), operationId);
        }
    }

    private synchronized void fail(String operationId, SqlState.SqlServerEntry desired,
                                   String code, String message, Exception cause) {
        if (!isActive(operationId, desired.serverName())) {
            return;
        }
        String safeMessage = message == null || message.isBlank()
            ? "SQL Server provisioning failed."
            : message;
        state.getServer(desired.serverName()).ifPresent(current -> state.putServer(
            current.withProvisioningState("Failed", code, safeMessage)));
        complete(operationId, "Failed", code, safeMessage);
        LOG.errorf(cause, "SQL Server provisioning failed: server=%s operation=%s",
            desired.serverName(), operationId);
    }

    private void complete(String operationId, String status, String code, String message) {
        SqlProvisioningOperation completed = finish(operationId, status, code, message);
        if (completed != null) {
            activeOperations.remove(key(completed.serverName()), operationId);
        }
    }

    /**
     * Marks an operation terminal and records it in completion order. Eviction follows that
     * order rather than {@code endTime}: operations finishing within one clock tick share an
     * {@code endTime}, and ties would leave the evicted operation to map iteration order.
     */
    private SqlProvisioningOperation finish(String operationId, String status, String code, String message) {
        boolean[] becameTerminal = {false};
        SqlProvisioningOperation finished = operations.computeIfPresent(operationId, (id, operation) -> {
            becameTerminal[0] = operation.inProgress();
            return operation.complete(status, code, message);
        });
        if (becameTerminal[0]) {
            synchronized (terminalOrder) {
                terminalOrder.addLast(operationId);
                while (terminalOrder.size() > MAX_TERMINAL_OPERATIONS) {
                    operations.remove(terminalOrder.removeFirst());
                }
            }
        }
        return finished;
    }

    private boolean isActive(String operationId, String serverName) {
        return operationId.equals(activeOperations.get(key(serverName)));
    }

    private static ExecutorService newExecutor() {
        return new ThreadPoolExecutor(
            WORKER_COUNT, WORKER_COUNT, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
                Thread thread = new Thread(runnable, "floci-az-sql-provisioner");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    @PreDestroy
    void shutdown() {
        clear();
        executor.shutdownNow();
    }

    public record SqlProvisioningOperation(
            String id,
            String serverName,
            String location,
            String resourceId,
            String status,
            Instant startTime,
            Instant endTime,
            String errorCode,
            String errorMessage
    ) {
        static SqlProvisioningOperation inProgress(String id, String serverName, String location,
                                                   String resourceId) {
            return new SqlProvisioningOperation(id, serverName, location, resourceId,
                "InProgress", Instant.now(), null, null, null);
        }

        SqlProvisioningOperation complete(String newStatus, String code, String message) {
            return new SqlProvisioningOperation(id, serverName, location, resourceId,
                newStatus, startTime, Instant.now(), code, message);
        }

        public boolean inProgress() {
            return "InProgress".equals(status);
        }
    }
}
