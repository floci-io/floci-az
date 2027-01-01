package io.floci.az.services.blob;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Shared Blob Storage and ADLS Gen2 Path lease state, and the leases of containers (Lease Container), kept under
 * {@link #containerKey} so they never collide with a blob's.
 *
 * <p>The Blob endpoint uses {@code PUT ?comp=lease}; the DFS endpoint used by
 * Hadoop ABFS uses {@code POST /filesystem/path} with {@code x-ms-lease-action}.
 * Both wire protocols share the same in-memory lease state so a path cannot be
 * leased independently through the Blob and DFS aliases.
 *
 * <p>Leases are also the coordination primitive of the Azure Functions host:
 * WebJobs singleton/timer locks and Durable Functions partition management
 * are blob leases. Lease state is kept in memory only — like a real lease it
 * is transient runtime state, and an emulator restart is equivalent to every
 * lease having expired.
 */
@ApplicationScoped
public class BlobLeaseService {

    private static final String CONTAINER_LEASE_PREFIX = "container-lease:";

    private static final String HEX = "[0-9a-fA-F]";
    private static final String HYPHENATED = HEX + "{8}-" + HEX + "{4}-" + HEX + "{4}-" + HEX + "{4}-" + HEX + "{12}";
    private static final String X_BYTE = "0[xX]" + HEX + "{1,2}";

    /**
     * The GUID string formats a proposed lease ID may take: Learn's Lease Blob and Lease Container point to .NET's
     * {@code Guid(String)} constructor, whose five formats are 32 digits ("N", which the Functions host sends),
     * hyphenated ("D"), braced ("B"), parenthesised ("P") and hexadecimal ("X"). The ID is kept as proposed, never
     * normalised, as Azurite does (Azure/Azurite#2812).
     */
    private static final Pattern PROPOSED_LEASE_ID = Pattern.compile(
            HEX + "{32}|" + HYPHENATED + "|\\{" + HYPHENATED + "\\}|\\(" + HYPHENATED + "\\)");

    /**
     * The "X" format, which {@code Guid(String)} documents more loosely than the others: each group may have from one
     * digit up to the number shown, and embedded spaces and a group's leading zeros are ignored, so it is matched with
     * both removed.
     */
    private static final Pattern HEXADECIMAL_LEASE_ID = Pattern.compile(
            "\\{0[xX]" + HEX + "{1,8},0[xX]" + HEX + "{1,4},0[xX]" + HEX + "{1,4},\\{"
                    + X_BYTE + "(?:," + X_BYTE + "){7}\\}\\}");

    private static final Pattern WHITESPACE = Pattern.compile("\\s");
    private static final Pattern LEADING_ZEROS = Pattern.compile("(?<=0[xX])0+(?=" + HEX + ")");

    /** The message Azure gives when a container with an active lease is deleted without its lease ID. */
    public static final String CONTAINER_LEASE_ID_MISSING =
            "There is currently a lease on the container and no lease ID was specified in the request.";

    private final Map<String, BlobLease> leases = new ConcurrentHashMap<>();

    /**
     * Dispatch one Lease Blob call for an existing blob. The caller has already
     * resolved the blob and 404s when it is absent; a lease operation never
     * modifies the blob, so its ETag/Last-Modified are echoed unchanged.
     * {@code hierarchicalNamespace} is whether the account has a hierarchical namespace, which changes a few
     * blob answers; a container lease ignores it.
     */
    public synchronized Response handleLeaseOp(AzureRequest request, String blobKey, boolean hierarchicalNamespace,
                                               String etag, String lastModifiedRfc1123) {
        Response response = dispatchLeaseOperation(request, blobKey, leases.get(blobKey), Instant.now(), false,
                hierarchicalNamespace);
        if (response.getStatus() >= 400) {
            return response;
        }
        return Response.fromResponse(response)
                .header("ETag", etag)
                .header("Last-Modified", lastModifiedRfc1123)
                .build();
    }


    /**
     * ADLS Gen2 Path Lease operation. Hadoop ABFS uses POST directly on the DFS path
     * rather than Blob Storage's PUT ?comp=lease wire shape. Lease state is shared
     * with Blob leases so both endpoints observe one coherent emulator lease.
     */
    public synchronized Response handleDataLakeLeaseOp(AzureRequest request, String blobKey,
                                                       boolean hierarchicalNamespace,
                                                       String etag, String lastModifiedRfc1123) {
        Response response = dispatchLeaseOperation(request, blobKey, leases.get(blobKey), Instant.now(), true,
                hierarchicalNamespace);
        if (response.getStatus() >= 400) {
            return response;
        }
        return Response.fromResponse(response)
                .header("ETag", etag)
                .header("Last-Modified", lastModifiedRfc1123)
                .build();
    }

    private Response dispatchLeaseOperation(AzureRequest request, String blobKey, BlobLease lease,
                                            Instant now, boolean dataLake, boolean hierarchicalNamespace) {
        String action = header(request, "x-ms-lease-action");
        // A blob of an account with a hierarchical namespace answers a few lease cases differently; a blob of an
        // account without one answers them as a container does (live probes 2026-12-13 and 2026-12-17).
        boolean hierarchicalBlob = hierarchicalNamespace && !isContainerLease(blobKey);
        return switch (action == null ? "" : action.toLowerCase()) {
            case "acquire" -> acquire(request, blobKey, lease, now, dataLake, hierarchicalBlob);
            case "renew" -> renew(request, blobKey, lease, now, dataLake, hierarchicalBlob);
            case "change" -> change(request, blobKey, lease, now, dataLake);
            case "release" -> release(request, blobKey, lease, now, dataLake);
            case "break" -> breakLease(request, blobKey, lease, now, dataLake);
            default -> error("InvalidHeaderValue",
                    "The value for one of the HTTP headers is not in the correct format.", 400, dataLake);
        };
    }

    private Response acquire(AzureRequest request, String blobKey, BlobLease lease, Instant now, boolean dataLake,
                             boolean hierarchicalBlob) {
        String durationHeader = header(request, "x-ms-lease-duration");
        if (durationHeader == null) {
            // Acquire takes no default: Learn lists x-ms-lease-duration as required for it.
            return error("MissingRequiredHeader",
                    "An HTTP header that's mandatory for this request is not specified.", 400, dataLake);
        }
        int duration = parseLeaseDuration(durationHeader);
        if (duration != -1 && (duration < 15 || duration > 60)) {
            return error("InvalidHeaderValue",
                    "The value for one of the HTTP headers is not in the correct format.", 400, dataLake);
        }
        String proposed = header(request, "x-ms-proposed-lease-id");
        if (proposed != null && !isGuid(proposed)) {
            return error("InvalidHeaderValue",
                    "The value for one of the HTTP headers is not in the correct format.", 400, dataLake);
        }

        BlobLease.State state = lease == null ? null : lease.stateAt(now);
        boolean reacquireSameId = proposed != null && lease != null && proposed.equalsIgnoreCase(lease.leaseId());
        // A breaking lease is still present. Only an acquire that names its ID learns that it is breaking, except on
        // a hierarchical blob, where that one gets LeaseAlreadyPresent too, as does any other ID.
        if (state == BlobLease.State.BREAKING && hierarchicalBlob) {
            return error("LeaseAlreadyPresent", "There is already a lease present.", 409, dataLake);
        }
        if (state == BlobLease.State.BREAKING && !reacquireSameId) {
            return error("LeaseAlreadyPresent", "There is already a lease present.", 409, dataLake);
        }
        if (state == BlobLease.State.BREAKING) {
            return error("LeaseIsBreakingAndCannotBeAcquired",
                    "The lease ID matched, but the lease is currently in breaking state and cannot be acquired until "
                            + "it is broken.", 409, dataLake);
        }
        if (state == BlobLease.State.LEASED && !reacquireSameId) {
            return error("LeaseAlreadyPresent", "There is already a lease present.", 409, dataLake);
        }

        String leaseId = proposed != null && !proposed.isBlank() ? proposed : UUID.randomUUID().toString();
        leases.put(blobKey, BlobLease.acquire(leaseId, duration, now));
        return Response.status(201)
                .header("x-ms-lease-id", leaseId)
                .build();
    }

    private Response renew(AzureRequest request, String blobKey, BlobLease lease, Instant now, boolean dataLake,
                           boolean hierarchicalBlob) {
        String leaseId = header(request, "x-ms-lease-id");
        if (leaseId == null || leaseId.isBlank()) {
            return error("MissingRequiredHeader",
                    "An HTTP header that's mandatory for this request is not specified.", 400, dataLake);
        }
        // Renewing where no lease is held (never leased, or released) is a mismatch, except on a hierarchical blob,
        // which answers the blob operation's missing lease.
        if (lease == null && !hierarchicalBlob) {
            return leaseIdMismatch(blobKey, dataLake);
        }
        if (lease == null) {
            return error("LeaseNotPresentWithBlobOperation", "There is currently no lease on the blob.", 412, dataLake);
        }
        BlobLease.State state = lease.stateAt(now);
        boolean broken = state == BlobLease.State.BREAKING || state == BlobLease.State.BROKEN;
        // A hierarchical blob tells any renew of a broken or breaking lease that it is broken; otherwise only a renew
        // with the lease's ID learns that.
        if (broken && hierarchicalBlob) {
            return leaseIsBroken(dataLake);
        }
        if (!lease.leaseId().equalsIgnoreCase(leaseId)) {
            return leaseIdMismatch(blobKey, dataLake);
        }
        if (broken) {
            return leaseIsBroken(dataLake);
        }
        leases.put(blobKey, lease.renewed(now));
        return Response.ok().header("x-ms-lease-id", lease.leaseId()).build();
    }

    private Response change(AzureRequest request, String blobKey, BlobLease lease, Instant now, boolean dataLake) {
        String leaseId = header(request, "x-ms-lease-id");
        String proposed = header(request, "x-ms-proposed-lease-id");
        if (leaseId == null || leaseId.isBlank() || proposed == null || proposed.isBlank()) {
            return error("MissingRequiredHeader",
                    "An HTTP header that's mandatory for this request is not specified.", 400, dataLake);
        }
        if (!isGuid(proposed)) {
            return error("InvalidHeaderValue",
                    "The value for one of the HTTP headers is not in the correct format.", 400, dataLake);
        }
        if (lease == null || !lease.activeAt(now)) {
            return noLease(blobKey, dataLake);
        }
        boolean alreadyChanged = lease.stateAt(now) == BlobLease.State.LEASED
                && proposed.equalsIgnoreCase(lease.leaseId());
        if (alreadyChanged) {
            // Learn's lease table: a change to the ID the lease already has succeeds, so a retried change is safe.
            return Response.ok().header("x-ms-lease-id", lease.leaseId()).build();
        }
        if (!lease.leaseId().equalsIgnoreCase(leaseId)) {
            return leaseIdMismatch(blobKey, dataLake);
        }
        if (lease.stateAt(now) == BlobLease.State.BREAKING) {
            return error("LeaseIsBreakingAndCannotBeChanged",
                    "The lease ID matched, but the lease is currently in breaking state and cannot be changed.",
                    409, dataLake);
        }
        BlobLease changed = lease.changed(proposed);
        leases.put(blobKey, changed);
        return Response.ok().header("x-ms-lease-id", changed.leaseId()).build();
    }

    private Response release(AzureRequest request, String blobKey, BlobLease lease, Instant now, boolean dataLake) {
        String leaseId = header(request, "x-ms-lease-id");
        if (leaseId == null || leaseId.isBlank()) {
            return error("MissingRequiredHeader",
                    "An HTTP header that's mandatory for this request is not specified.", 400, dataLake);
        }
        // With no lease held a release is a mismatch, on a container and a blob alike (live probe 2026-12-13).
        if (lease == null || !lease.leaseId().equalsIgnoreCase(leaseId)) {
            return leaseIdMismatch(blobKey, dataLake);
        }
        leases.remove(blobKey);
        return Response.ok().build();
    }

    /**
     * Break Lease. A leased lease starts breaking; a breaking one breaks sooner when the request gives a shorter
     * {@code x-ms-lease-break-period} and keeps its break when it gives none; a broken one stays broken and answers
     * 202 with a lease time of 0. With no lease, or an expired one, there is nothing to break.
     * <p>A break with no period on a breaking lease keeps the running break, for an infinite lease as for a fixed one.
     * Learn (Lease Blob, Lease Container) says only that without the header "a fixed-duration lease breaks after the
     * remaining lease period elapses, and an infinite lease breaks immediately", and its outcome table has no
     * no-period row for a breaking lease. Azurite's {@code LeaseBreakingState.break} returns the state unchanged when
     * no period is given, so the current break stands.
     */
    private Response breakLease(AzureRequest request, String blobKey, BlobLease lease, Instant now, boolean dataLake) {
        BlobLease.State state = lease == null ? null : lease.stateAt(now);
        if (state == null || state == BlobLease.State.EXPIRED) {
            return noLease(blobKey, dataLake);
        }
        String breakPeriodHeader = header(request, "x-ms-lease-break-period");
        int breakPeriod = breakPeriodHeader == null
                ? defaultBreakPeriod(lease, now) : parseBreakPeriod(breakPeriodHeader);
        if (breakPeriod < 0 || breakPeriod > 60) {
            return error("InvalidHeaderValue",
                    "The value for one of the HTTP headers is not in the correct format.", 400, dataLake);
        }
        if (state == BlobLease.State.BROKEN) {
            return breakAccepted(lease, now);
        }
        if (state == BlobLease.State.BREAKING && breakPeriodHeader == null) {
            return breakAccepted(lease, now);
        }
        BlobLease broken = lease.broken(breakPeriod, now);
        leases.put(blobKey, broken);
        return breakAccepted(broken, now);
    }

    private static Response breakAccepted(BlobLease lease, Instant now) {
        return Response.status(202)
                .header("x-ms-lease-time", String.valueOf(lease.remainingBreakSeconds(now)))
                .build();
    }

    /** Without a break period an infinite lease breaks at once and a fixed one runs out its term. */
    private static int defaultBreakPeriod(BlobLease lease, Instant now) {
        if (lease.expiresAt() == null) {
            return 0;
        }
        return (int) Math.max(0, Duration.between(now, lease.expiresAt()).getSeconds());
    }

    /** The {@code x-ms-lease-duration} value, or 0 (outside every valid range) when it is not a number. */
    private static int parseLeaseDuration(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The {@code x-ms-lease-break-period} value, or -1 when it is not a number. */
    private static int parseBreakPeriod(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** {@code LeaseNotPresentWithLeaseOperation}, naming the container or the blob the lease is on. */
    private static Response noLease(String key, boolean dataLake) {
        return error("LeaseNotPresentWithLeaseOperation",
                "There is currently no lease on the " + leasedResource(key) + ".", 409, dataLake);
    }

    /** {@code LeaseIdMismatchWithLeaseOperation}, naming the container or the blob the lease is on. */
    private static Response leaseIdMismatch(String key, boolean dataLake) {
        return error("LeaseIdMismatchWithLeaseOperation",
                "The lease ID specified did not match the lease ID for the " + leasedResource(key) + ".",
                409, dataLake);
    }

    private static Response leaseIsBroken(boolean dataLake) {
        return error("LeaseIsBrokenAndCannotBeRenewed",
                "The lease ID matched, but the lease has been broken explicitly and cannot be renewed.", 409, dataLake);
    }

    private static boolean isContainerLease(String key) {
        return key.startsWith(CONTAINER_LEASE_PREFIX);
    }

    /** What Azure's lease messages call the resource: a Lease Container key is a container, any other a blob. */
    private static String leasedResource(String key) {
        if (isContainerLease(key)) {
            return "container";
        }
        return "blob";
    }

    private static Response error(String code, String message, int status, boolean dataLake) {
        AzureErrorResponse error = new AzureErrorResponse(code, message);
        return dataLake ? error.toDataLakeJsonResponse(status) : error.toXmlResponse(status);
    }

    private static boolean isGuid(String value) {
        if (PROPOSED_LEASE_ID.matcher(value).matches()) {
            return true;
        }
        String compact = WHITESPACE.matcher(value).replaceAll("");
        return HEXADECIMAL_LEASE_ID.matcher(LEADING_ZEROS.matcher(compact).replaceAll("")).matches();
    }

    /**
     * Run a blob operation atomically with respect to lease transitions: this
     * holds the same monitor as {@link #handleLeaseOp}, so a competing
     * acquire/break/release cannot interleave with the supplied operation.
     * Every mutation of blob or lease state — including its precondition
     * checks (existence, conditional headers, {@link #validateWrite}) — must
     * run inside this to stay linearized with lease operations and with
     * container deletion sweeps.
     */
    public synchronized Response exclusively(Supplier<Response> operation) {
        return operation.get();
    }

    /** {@link #exclusively(Supplier)} for mutations that produce no response. */
    public synchronized void exclusively(Runnable operation) {
        operation.run();
    }

    /**
     * Lease guard for write/delete operations on a blob. Returns null when the
     * operation may proceed, otherwise the 412 the Blob service contract
     * requires. Call only inside {@link #exclusively}.
     */
    Response validateWrite(AzureRequest request, String blobKey) {
        String requestLeaseId = header(request, "x-ms-lease-id");
        BlobLease lease = leases.get(blobKey);
        boolean active = lease != null && lease.activeAt(Instant.now());
        if (!active && requestLeaseId == null) {
            return null;
        }
        if (!active) {
            return new AzureErrorResponse("LeaseNotPresentWithBlobOperation",
                    "There is currently no lease on the blob.").toXmlResponse(412);
        }
        if (requestLeaseId == null) {
            return new AzureErrorResponse("LeaseIdMissing",
                    "There is currently a lease on the blob and no lease ID was specified in the request.")
                    .toXmlResponse(412);
        }
        if (!lease.leaseId().equalsIgnoreCase(requestLeaseId)) {
            return new AzureErrorResponse("LeaseIdMismatchWithBlobOperation",
                    "The lease ID specified did not match the lease ID for the blob.")
                    .toXmlResponse(412);
        }
        return null;
    }

    /**
     * Snapshot Blob ignores an active lease unless the caller explicitly supplies a lease ID.
     * When supplied, the ID must still identify the active lease. Call only inside
     * {@link #exclusively}.
     */
    Response validateSnapshot(AzureRequest request, String blobKey) {
        return header(request, "x-ms-lease-id") == null ? null : validateWrite(request, blobKey);
    }

    /** Data Lake variant of {@link #validateWrite} using the DFS JSON error envelope. */
    Response validateDataLakeWrite(AzureRequest request, String blobKey) {
        String requestLeaseId = header(request, "x-ms-lease-id");
        BlobLease lease = leases.get(blobKey);
        boolean active = lease != null && lease.activeAt(Instant.now());
        if (!active && requestLeaseId == null) {
            return null;
        }
        if (!active) {
            return error("LeaseNotPresentWithBlobOperation",
                    "There is currently no lease on the path.", 412, true);
        }
        if (requestLeaseId == null) {
            return error("LeaseIdMissing",
                    "There is currently a lease on the path and no lease ID was specified in the request.",
                    412, true);
        }
        if (!lease.leaseId().equalsIgnoreCase(requestLeaseId)) {
            return error("LeaseIdMismatchWithBlobOperation",
                    "The lease ID specified did not match the lease ID for the path.", 412, true);
        }
        return null;
    }

    /** Stamp x-ms-lease-status/-state (+ -duration when leased) with the blob's real lease state. */
    public void addLeaseHeaders(Response.ResponseBuilder rb, String blobKey) {
        LeaseView view = leaseView(blobKey);
        rb.header("x-ms-lease-status", view.status()).header("x-ms-lease-state", view.state());
        if (view.duration() != null) {
            rb.header("x-ms-lease-duration", view.duration());
        }
    }

    /**
     * The lease status, state and duration of {@code key} as Azure reports them, in headers and in listings.
     *
     * @param duration {@code infinite} or {@code fixed} while leased, otherwise null
     */
    public record LeaseView(String status, String state, String duration) {}

    public LeaseView leaseView(String key) {
        BlobLease lease = leases.get(key);
        if (lease == null) {
            return new LeaseView("unlocked", "available", null);
        }
        return switch (lease.stateAt(Instant.now())) {
            case LEASED -> new LeaseView("locked", "leased", lease.expiresAt() == null ? "infinite" : "fixed");
            case BREAKING -> new LeaseView("locked", "breaking", null);
            case EXPIRED -> new LeaseView("unlocked", "expired", null);
            case BROKEN -> new LeaseView("unlocked", "broken", null);
        };
    }

    /**
     * The lease key of a container's own lease (Lease Container). Blob keys are {@code account/container/blob}, so
     * this prefix keeps the two apart and a container sweep removes blob leases without guessing at this one.
     */
    static String containerKey(String accountName, String containerName) {
        return CONTAINER_LEASE_PREFIX + accountName + "/" + containerName;
    }

    /**
     * Lease guard for Delete Container: a container with an active lease is deleted only with its lease ID, and a
     * lease ID names a lease the container must have. Returns null when the delete may proceed. Call only inside
     * {@link #exclusively}.
     */
    Response validateContainerDelete(AzureRequest request, String containerKey) {
        if (hasActiveContainerLease(containerKey) && header(request, "x-ms-lease-id") == null) {
            return new AzureErrorResponse("LeaseIdMissing", CONTAINER_LEASE_ID_MISSING).toXmlResponse(412);
        }
        return validateContainerLeaseId(request, containerKey);
    }

    /**
     * Whether the container lease under {@code containerKey} is active (leased or breaking). The Data Lake
     * filesystem delete and the ARM container delete carry no lease ID, so an active lease refuses them. Call only
     * inside {@link #exclusively}.
     */
    boolean hasActiveContainerLease(String containerKey) {
        BlobLease lease = leases.get(containerKey);
        return lease != null && lease.activeAt(Instant.now());
    }

    /**
     * The optional {@code x-ms-lease-id} condition of the other container operations (Get Container Properties, Get
     * and Set Container ACL): without the header the operation goes ahead whatever the lease; with it, the ID must
     * name the container's active lease. Returns null when the operation may proceed.
     */
    Response validateContainerLeaseId(AzureRequest request, String containerKey) {
        String requestLeaseId = header(request, "x-ms-lease-id");
        if (requestLeaseId == null) {
            return null;
        }
        BlobLease lease = leases.get(containerKey);
        if (lease == null || !lease.activeAt(Instant.now())) {
            return new AzureErrorResponse("LeaseNotPresentWithContainerOperation",
                    "There is currently no lease on the container.").toXmlResponse(412);
        }
        if (!lease.leaseId().equalsIgnoreCase(requestLeaseId)) {
            return new AzureErrorResponse("LeaseIdMismatchWithContainerOperation",
                    "The lease ID specified did not match the lease ID for the container.").toXmlResponse(412);
        }
        return null;
    }

    public synchronized void onBlobDeleted(String blobKey) {
        leases.remove(blobKey);
    }

    /** Drops the leases of a deleted container: its blobs' ({@code account/container/...}) and its own. */
    public synchronized void onContainerDeleted(String blobKeyPrefix) {
        leases.keySet().removeIf(k -> k.startsWith(blobKeyPrefix));
        String containerPath = blobKeyPrefix.endsWith("/")
                ? blobKeyPrefix.substring(0, blobKeyPrefix.length() - 1) : blobKeyPrefix;
        leases.remove(CONTAINER_LEASE_PREFIX + containerPath);
    }

    public synchronized void clear() {
        leases.clear();
    }

    private static String header(AzureRequest request, String name) {
        return request.headers().getHeaderString(name);
    }
}
