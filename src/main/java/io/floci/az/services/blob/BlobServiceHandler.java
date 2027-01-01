package io.floci.az.services.blob;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AuthContext;
import io.floci.az.core.AuthType;
import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.DataLakeRequestShape;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.StorageControlBody;
import io.floci.az.core.StoredObject;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.XmlUtils;
import io.floci.az.core.auth.AuthPipeline;
import io.floci.az.core.auth.AuthenticationFailed;
import io.floci.az.core.auth.StorageAccessRefusal;
import io.floci.az.core.auth.StorageAccountGate;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.auth.StorageSasToken;
import io.floci.az.core.auth.StorageServiceVersion;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;

import javax.xml.stream.XMLStreamException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class BlobServiceHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOGGER = Logger.getLogger(BlobServiceHandler.class);
    /** The container-level {@code comp} values the Blob REST API defines, implemented here or not. */
    private static final Set<String> CONTAINER_COMPS =
            Set.of("list", "blobs", "batch", "acl", "lease", "metadata", "rename", "undelete");
    private static final DateTimeFormatter RFC1123_DATE_TIME = DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneId.of("GMT"));
    /**
     * RFC 850's obsolete HTTP-date, {@code Sunday, 06-Nov-94 08:49:37 GMT}, which a recipient must accept
     * (RFC 9110 5.6.7). A two-digit year more than 50 years ahead is the most recent past year with those digits.
     */
    private static final DateTimeFormatter RFC850_DATE_TIME = new DateTimeFormatterBuilder()
            .appendPattern("EEEE, dd-MMM-")
            .appendValueReduced(ChronoField.YEAR, 2, 2, LocalDate.now(ZoneOffset.UTC).minusYears(49))
            .appendPattern(" HH:mm:ss 'GMT'")
            .toFormatter(Locale.US)
            .withZone(ZoneId.of("GMT"));
    /** ANSI C's {@code asctime()} HTTP-date, {@code Sun Nov  6 08:49:37 1994}, also obsolete and also accepted. */
    private static final DateTimeFormatter ASCTIME_DATE_TIME = DateTimeFormatter
            .ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.US)
            .withZone(ZoneId.of("GMT"));

    private static final String NS_PREFIX  = "__ns__:";
    private static final String BLK_PREFIX = "__blk__:";
    /** Account-level service properties kept in the blob store; {@code __} keeps them out of container and blob listings. */
    static final String SERVICE_PROPS_PREFIX = "__svcprops__:";
    static final String SNAPSHOT_PREFIX = "__snapshot__:";
    private static final String VERSION_ID_HEADER = "x-ms-version-id";
    private static final String VERSION_ID_PARAMETER = "versionid";
    private static final String DELETE_TYPE_PARAMETER = "deletetype";
    private static final String DELETE_TYPE_PERMANENT_HEADER = "x-ms-delete-type-permanent";
    private static final String USER_METADATA_PREFIX = "UserMeta:";
    private static final String CREATION_TIME_KEY = "CreationTime";
    /** Container record metadata: the {@code x-ms-blob-public-access} level, absent when the container is private. */
    private static final String PUBLIC_ACCESS_KEY = "PublicAccess";
    private static final String PUBLIC_ACCESS_HEADER = "x-ms-blob-public-access";
    /** The message of a From URL copy whose source read was refused as unauthenticated (401), as Azure words it. */
    private static final String COPY_SOURCE_UNAUTHENTICATED_MESSAGE = "Server failed to authenticate the request. "
            + "Please refer to the information in the www-authenticate header.";
    /** The message of a From URL copy whose {@code x-ms-copy-source-authorization} is malformed, as Azure words it. */
    private static final String COPY_SOURCE_MALFORMED_MESSAGE = "Authentication information is not given in the "
            + "correct format. Check the value of Authorization header.";
    /** The header a From URL copy carries the source's own credential in. */
    private static final String COPY_SOURCE_AUTHORIZATION_HEADER = "x-ms-copy-source-authorization";
    /** The first service version that reports a refused copy source's status and error code. */
    private static final String COPY_SOURCE_DETAILS_VERSION = "2024-02-04";
    /**
     * The message of a {@code 403} From URL copy whose {@code x-ms-copy-source-authorization} names a scheme other
     * than {@code Bearer}, as Azure words it for a source without a SAS (live probe, 2026-12-13); a source with a SAS
     * reuses it for the same refusal. It is also the message of a source SAS that is out of its time window or not
     * signed by an account key (live probe, 2026-12-14), and of an asynchronous Copy Blob source it cannot read.
     */
    private static final String COPY_SOURCE_UNVERIFIABLE_MESSAGE = "Server failed to authenticate the request. "
            + "Make sure the value of Authorization header is formed correctly including the signature.";
    /** Container record metadata: the stored access policies, as the {@code SignedIdentifiers} document. */
    static final String SIGNED_IDENTIFIERS_KEY = "SignedIdentifiers";
    /** The permission letters a container's stored access policy may grant. */
    private static final String CONTAINER_POLICY_PERMISSIONS = "racwdxyltfmeopi";
    private static final String ACCESS_TIER_KEY = "AccessTier";
    private static final String ACCESS_TIER_CHANGE_TIME_KEY = "AccessTierChangeTime";
    private static final String CUSTOMER_PROVIDED_KEY_SHA256 = "CustomerProvidedKeySha256";
    private static final String DATALAKE_APPEND_PREFIX = "__abfs_append__:";
    private static final String DATALAKE_OWNER = DataLakePathOperations.DEFAULT_OWNER;
    private static final String DATALAKE_GROUP = DataLakePathOperations.DEFAULT_GROUP;
    private static final String DATALAKE_FILE_PERMISSIONS = DataLakePathOperations.DEFAULT_FILE_PERMISSIONS;
    private static final String DATALAKE_DIRECTORY_PERMISSIONS = DataLakePathOperations.DEFAULT_DIRECTORY_PERMISSIONS;
    private static final String DATALAKE_RESOURCE_TYPE_KEY = DataLakePathOperations.RESOURCE_TYPE;
    private static final String DATALAKE_OWNER_KEY = DataLakePathOperations.OWNER_KEY;
    private static final String DATALAKE_GROUP_KEY = DataLakePathOperations.GROUP_KEY;
    private static final String DATALAKE_PERMISSIONS_KEY = DataLakePathOperations.PERMISSIONS_KEY;
    private static final String DATALAKE_ACL_KEY = DataLakePathOperations.ACL_KEY;
    private static final String DATALAKE_PROPERTIES_KEY = DataLakePathOperations.PROPERTIES_KEY;
    private static final String DATALAKE_FILESYSTEM_PROPERTIES_KEY = "DataLakeFilesystemProperties";
    private static final String DATALAKE_DEFAULT_FILE_ACL = "user::rw-,group::r--,other::---";
    private static final String DATALAKE_DEFAULT_DIRECTORY_ACL = "user::rwx,group::r-x,other::---";
    private static final Map<String, String> BLOB_HTTP_PROPERTY_HEADERS = Map.of(
            "x-ms-blob-cache-control", HttpHeaders.CACHE_CONTROL,
            "x-ms-blob-content-disposition", "Content-Disposition",
            "x-ms-blob-content-encoding", HttpHeaders.CONTENT_ENCODING,
            "x-ms-blob-content-language", HttpHeaders.CONTENT_LANGUAGE,
            "x-ms-blob-content-md5", "Content-MD5");
    private static final StoredObject NS_SENTINEL =
            new StoredObject("", new byte[0], Map.of(), Instant.EPOCH, "");

    /** The most blocks a Put Block List may commit. */
    private static final int MAX_COMMITTED_BLOCKS = 50_000;

    /**
     * Matches {@code <Latest>}, {@code <Committed>}, or {@code <Uncommitted>} elements
     * inside a PutBlockList XML body — e.g. {@code <Latest>BASE64ID</Latest>}.
     * Group 1 is the element name, group 2 the block ID.
     */
    private static final Pattern BLOCK_LIST_PATTERN =
            Pattern.compile("<(Latest|Committed|Uncommitted)>([^<]+)</\\1>");

    private final StorageBackend<String, StoredObject> store;

    private final EmulatorConfig config;
    private final Map<String, Boolean> hierarchicalNamespaceOverrides = new ConcurrentHashMap<>();
    private final Map<String, String> accountAccessTiers = new ConcurrentHashMap<>();
    /** Accounts whose ARM {@code allowBlobPublicAccess} is {@code false}, lowercased: no container there is public. */
    private final Set<String> publicAccessDisallowedAccounts = ConcurrentHashMap.newKeySet();

    private final UserDelegationKeyService userDelegationKeyService;
    private final StorageSasAuthorization sasAuthorization;
    private final DataLakePathOperations dataLakePathOperations;

    private final BlobLeaseService leaseService;
    private final BlobAccessGate accessGate;
    private final StorageAccountGate accountGate;
    private final AuthPipeline authPipeline;
    private final BlobEtags etags = new BlobEtags();
    private final BlobSoftDelete softDelete;
    private final BlobVersions versions;

    @Inject
    public BlobServiceHandler(StorageFactory storageFactory, EmulatorConfig config,
                              UserDelegationKeyService userDelegationKeyService,
                              StorageSasAuthorization sasAuthorization,
                              BlobLeaseService leaseService,
                              BlobAccessGate accessGate,
                              AuthPipeline authPipeline,
                              StorageAccountGate accountGate) {
        this.config = config;
        this.accountGate = accountGate;
        this.accessGate = accessGate;
        this.authPipeline = authPipeline;
        this.userDelegationKeyService = userDelegationKeyService;
        this.sasAuthorization = sasAuthorization;
        this.leaseService = leaseService;
        this.store = storageFactory.create("blob");
        this.dataLakePathOperations = new DataLakePathOperations(store);
        this.softDelete = new BlobSoftDelete(store, this::isHierarchicalNamespaceEnabled, Clock.systemUTC());
        this.versions = new BlobVersions(store, softDelete);
    }

    @Override
    public String getServiceType() {
        return "blob";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().blob().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(".blob.core.windows.net")
                .host(".dfs.core.windows.net")   // Data Lake Gen2 shares the blob handler
                .build();

    }

    @Override
    public Response handle(AzureRequest request) {
        return handleAdmitted(request.withStorageAdmission(accountGate.admit(request.accountName())));
    }

    private Response handleAdmitted(AzureRequest request) {
        String path = request.resourcePath();
        String method = request.method();
        Map<String, String> query = request.queryParams();

        LOGGER.infof("BlobService handling: %s %s", method, path);

        // The gate and the operation must see the same blob: a %2F-encoded "..", which the HTTP layer does not
        // resolve, would otherwise pass a directory SAS check on one path and act on another.
        String resolvedPath = resolveDotSegments(path);
        String gatedPath = resolvedPath == null ? path : resolvedPath;
        Optional<Response> refusal = accessGate.refusal(request, gatedPath,
                container -> publicAccessLevel(request.accountName(), container));
        Response response;
        if (resolvedPath != null && isPlainRootHead(request, gatedPath)) {
            response = new AzureErrorResponse("InvalidUri", "The request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        } else if (request.authContext() != null && !request.authContext().isValid()) {
            response = AuthenticationFailed.xml(request.authContext().failureDetail());
        } else if (refusal.isPresent()) {
            response = refusal.get();
        } else if (isDataLakeRequest(request) && softDelete.policy(request.accountName()).isPresent()) {
            response = new AzureErrorResponse("EndpointUnsupportedAccountFeatures",
                    "This endpoint does not support BlobStorageEvents or SoftDelete. Please disable these account "
                            + "features if you would like to use this endpoint.")
                    .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
        } else if (path.isEmpty() || path.equals("/")) {
            if ("GET".equalsIgnoreCase(method) && "list".equals(query.get("comp"))) {
                response = listContainers(request);
            } else if ("GET".equalsIgnoreCase(method) && "blobs".equals(query.get("comp"))) {
                response = findBlobsByTags(request, null);
            } else if ("POST".equalsIgnoreCase(method) && "service".equals(query.get("restype"))
                    && "userdelegationkey".equals(query.get("comp"))) {
                response = getUserDelegationKey(request);
            } else if ("POST".equalsIgnoreCase(method) && "batch".equals(query.get("comp"))) {
                // Batch at service scope: each sub-request names its own container.
                response = submitBatch(request, null);
            } else if ("service".equals(query.get("restype")) && "properties".equals(query.get("comp"))) {
                if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
                    response = getBlobServiceProperties(request.accountName());
                } else if ("PUT".equalsIgnoreCase(method)) {
                    response = setBlobServiceProperties(request);
                } else {
                    response = notImplemented();
                }
            } else {
                response = notImplemented();
            }
        } else {
            String[] parts = gatedPath.split("/", 2);
            String containerName = parts[0];
            String blobName = parts.length > 1 ? parts[1] : "";
            boolean invalidBlobName = resolvedPath == null;

            String comp = query.get("comp");
            String action = query.get("action");
            boolean dataLakeRequest = isDataLakeRequest(request);

            if (invalidBlobName) {
                AzureErrorResponse error = new AzureErrorResponse(
                        "InvalidUri", "The requested URI does not represent any resource on the server.");
                response = dataLakeRequest
                        ? error.toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode())
                        : error.toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            } else if (blobName.isEmpty()) {
                if (dataLakeRequest && "filesystem".equals(query.get("resource"))
                        && (comp != null || action != null)) {
                    // ADLS filesystem operations do not use Blob-style `comp` or path `action`
                    // dispatch. Fail closed so unsupported query shapes cannot be mistaken for
                    // List Paths or another filesystem operation.
                    response = dataLakeNotImplemented();
                } else if (dataLakeRequest && "filesystem".equals(query.get("resource"))) {
                    if ("GET".equalsIgnoreCase(method)) {
                        response = listDataLakePaths(request, containerName);
                    } else if ("HEAD".equalsIgnoreCase(method)) {
                        response = getDataLakeFilesystemProperties(request, containerName);
                    } else if ("PATCH".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                            && "PATCH".equalsIgnoreCase(request.headers().getHeaderString("X-Http-Method-Override"))) {
                        response = setDataLakeFilesystemProperties(request, containerName);
                    } else if ("PUT".equalsIgnoreCase(method)) {
                        response = createDataLakeFilesystem(request, containerName);
                    } else if ("DELETE".equalsIgnoreCase(method)) {
                        response = deleteDataLakeFilesystem(request, containerName);
                    } else {
                        response = dataLakeNotImplemented();
                    }
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && (action == null || "getStatus".equals(action))) {
                    response = getDataLakeRootPathStatus(request, containerName);
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && "getAccessControl".equals(action)) {
                    response = getDataLakeAccessControl(request, containerName, null);
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && "checkAccess".equals(action)) {
                    response = checkDataLakeAccess(request, containerName, null);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "setAccessControl".equals(action)) {
                    response = setDataLakeAccessControl(request, containerName, null);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "setProperties".equals(action)) {
                    response = setDataLakePathProperties(request, containerName, null);
                } else if ("GET".equalsIgnoreCase(method) && "list".equals(comp)) {
                    response = listBlobs(request, containerName);
                } else if ("GET".equalsIgnoreCase(method) && "blobs".equals(comp)) {
                    response = findBlobsByTags(request, containerName);
                } else if ("POST".equalsIgnoreCase(method) && "batch".equals(comp)) {
                    response = submitBatch(request, containerName);
                } else if ("acl".equals(comp) && "container".equals(query.get("restype"))) {
                    response = containerAcl(request, containerName);
                } else if ("PUT".equalsIgnoreCase(method) && "lease".equals(comp)
                        && "container".equals(query.get("restype"))) {
                    response = leaseContainer(request, containerName);
                } else if ("metadata".equals(comp) && "container".equals(query.get("restype"))) {
                    response = containerMetadata(request, containerName);
                } else if (comp != null && !CONTAINER_COMPS.contains(comp)) {
                    response = invalidComp(comp);
                } else if (comp != null) {
                    // Container ops are multiplexed onto the same URL by `comp` (rename, undelete, ...);
                    // the ones not routed above are not implemented. This branch must stay ABOVE the
                    // restype=container ones: they ignore `comp`, so an unknown container op would
                    // otherwise land in createContainer and answer 409.
                    response = notImplemented();
                } else if ("PUT".equalsIgnoreCase(method) && "container".equals(query.get("restype"))) {
                    response = createContainer(request, containerName);
                } else if ("DELETE".equalsIgnoreCase(method) && "container".equals(query.get("restype"))) {
                    response = deleteContainer(request, containerName);
                } else if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) && "container".equals(query.get("restype"))) {
                    response = getContainer(request, containerName, "HEAD".equalsIgnoreCase(method));
                } else {
                    response = dataLakeRequest ? dataLakeNotImplemented() : notImplemented();
                }
            } else {
                String renameSource = request.headers().getHeaderString("x-ms-rename-source");

                if (query.containsKey(VERSION_ID_PARAMETER) && (dataLakeRequest || query.containsKey("snapshot"))) {
                    response = cannotNameAVersion();
                } else if (dataLakeRequest && "PUT".equalsIgnoreCase(method) && renameSource != null) {
                    response = renameDataLakePath(request, containerName, blobName, renameSource);
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && (action == null || "getStatus".equals(action))) {
                    response = getDataLakePathStatus(request, containerName, blobName);
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && "getAccessControl".equals(action)) {
                    response = getDataLakeAccessControl(request, containerName, blobName);
                } else if (dataLakeRequest && "HEAD".equalsIgnoreCase(method)
                        && "checkAccess".equals(action)) {
                    response = checkDataLakeAccess(request, containerName, blobName);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "append".equals(action)) {
                    response = appendDataLakePath(request, containerName, blobName);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "flush".equals(action)) {
                    response = flushDataLakePath(request, containerName, blobName);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "setProperties".equals(action)) {
                    response = setDataLakePathProperties(request, containerName, blobName);
                } else if (dataLakeRequest && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))
                        && "setAccessControl".equals(action)) {
                    response = setDataLakeAccessControl(request, containerName, blobName);
                } else if (dataLakeRequest && "POST".equalsIgnoreCase(method)
                        && request.headers().getHeaderString("x-ms-lease-action") != null) {
                    response = leaseDataLakePath(request, containerName, blobName);
                } else if (dataLakeRequest && "PUT".equalsIgnoreCase(method)
                        && action == null && ("file".equals(query.get("resource"))
                        || "directory".equals(query.get("resource")))) {
                    response = blobName.contains("//")
                            ? new AzureErrorResponse("InvalidUri", "The request URI is invalid.")
                                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode())
                            : createDataLakePath(request, containerName, blobName);
                } else if (dataLakeRequest && action != null) {
                    // Never allow an ADLS Path Update action to fall through into PutBlob:
                    // Hadoop setProperties/setAccessControl requests have empty bodies and a
                    // generic blob write would silently truncate the file.
                    response = dataLakeNotImplemented();
                } else if (dataLakeRequest && "PUT".equalsIgnoreCase(method)) {
                    // Every Hadoop ABFS 3.3.4 DFS PUT shape is explicitly handled above
                    // (create, rename, append/flush, properties, ACL). An unknown DFS PUT
                    // must fail closed rather than being mistaken for a Blob Put operation.
                    response = dataLakeNotImplemented();
                } else if ("tags".equals(comp)) {
                    // Ahead of the snapshot guard: Set Blob Tags accepts a snapshot. Never let it
                    // fall through to Get Blob, which would answer with the blob content.
                    if ("GET".equalsIgnoreCase(method)) {
                        response = getBlobTags(request, containerName, blobName);
                    } else if ("PUT".equalsIgnoreCase(method)) {
                        response = setBlobTags(request, containerName, blobName);
                    } else {
                        response = notImplemented();
                    }
                } else if ("PUT".equalsIgnoreCase(method) && "tier".equals(comp)) {
                    response = setBlobTier(request, containerName, blobName);
                } else if (request.queryParams().containsKey("snapshot") && !"GET".equalsIgnoreCase(method)
                        && !"HEAD".equalsIgnoreCase(method) && !"DELETE".equalsIgnoreCase(method)) {
                    response = snapshotIsImmutable();
                } else if (query.containsKey(VERSION_ID_PARAMETER) && !"GET".equalsIgnoreCase(method)
                        && !"HEAD".equalsIgnoreCase(method) && !"DELETE".equalsIgnoreCase(method)) {
                    response = cannotNameAVersion();
                } else if ("PUT".equalsIgnoreCase(method) && "lease".equals(comp)) {
                    response = leaseBlob(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "snapshot".equals(comp)) {
                    response = snapshotBlob(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "undelete".equals(comp)) {
                    response = undeleteBlob(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "metadata".equals(comp)) {
                    response = setBlobMetadata(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "properties".equals(comp)) {
                    response = setBlobProperties(request, containerName, blobName);
                } else if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                        && "metadata".equals(comp)) {
                    response = getBlobMetadata(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "block".equals(comp)) {
                    response = hasCopySource(request)
                            ? putBlockFromUrl(request, containerName, blobName)
                            : putBlock(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "blocklist".equals(comp)) {
                    response = putBlockList(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && "appendblock".equals(comp)) {
                    // Append Block From URL names its source instead of sending a body; appending the
                    // empty body would answer 201 while nothing from the source arrives.
                    response = hasCopySource(request)
                            ? notImplemented()
                            : appendBlock(request, containerName, blobName);
                } else if (("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                        && "blocklist".equals(comp)) {
                    response = getBlockList(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && isCopyBlob(request, comp)) {
                    response = copyBlob(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && isPutBlobFromUrl(request, comp)) {
                    response = putBlobFromUrl(request, containerName, blobName);
                } else if ("PUT".equalsIgnoreCase(method) && isPutBlob(request, comp)) {
                    response = putBlob(request, containerName, blobName);
                } else if (dataLakeRequest && "GET".equalsIgnoreCase(method)) {
                    response = readDataLakePath(request, containerName, blobName);
                } else if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
                    response = getBlob(request, containerName, blobName, "HEAD".equalsIgnoreCase(method));
                } else if ("DELETE".equalsIgnoreCase(method)) {
                    response = dataLakeRequest
                            ? deleteDataLakePath(request, containerName, blobName)
                            : deleteBlob(request, containerName, blobName);
                } else {
                    response = dataLakeRequest ? dataLakeNotImplemented() : notImplemented();
                }
            }
        }

        if (isDataLakeRequest(request) && response.getStatus() >= 400) {
            response = normalizeDataLakeErrorResponse(response);
        }

        // An AuthenticationFailed carries the request id its message names.
        String requestId = Objects.requireNonNullElseGet(
                response.getHeaderString("x-ms-request-id"), () -> UUID.randomUUID().toString());
        return Response.fromResponse(response)
                .header("x-ms-request-id", null)
                .header("x-ms-request-id", requestId)
                .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                .header("Date", RFC1123_DATE_TIME.format(Instant.now()))
                .build();
    }

    private Response getUserDelegationKey(AzureRequest request) {
        if (request.authContext() == null || request.authContext().type() != AuthType.BEARER) {
            return new AzureErrorResponse("AuthenticationFailed",
                    "Server failed to authenticate the request. Make sure the value of Authorization header "
                            + "is formed correctly including the signature.")
                    .toXmlResponse(Response.Status.FORBIDDEN.getStatusCode());
        }
        return userDelegationKeyService.create(request);
    }

    private Response notImplemented() {
        return new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                .toXmlResponse(501);
    }

    /**
     * A container-level {@code comp} the Blob service does not have: Azure answers {@code 400
     * InvalidQueryParameterValue} naming it, for a key and an account SAS alike (live probe 2026-12-13). A {@code comp}
     * the service has but floci-az does not implement (rename, undelete) stays {@code 501}.
     */
    private static Response invalidComp(String comp) {
        return new BlobTagException(400, "InvalidQueryParameterValue",
                "Value for one of the query parameters specified in the request URI is invalid.",
                Map.of("QueryParameterName", "comp", "QueryParameterValue", comp)).toResponse();
    }

    private Response dataLakeNotImplemented() {
        return new AzureErrorResponse("NotImplemented", "The requested Data Lake operation is not implemented.")
                .toDataLakeJsonResponse(501);
    }

    /**
     * The resource path ({@code container/blob}) with the blob name's {@code .} and {@code ..} segments resolved, or
     * null when the name climbs above the container or resolves to nothing, which the handler answers with
     * 400 InvalidUri. The HTTP layer resolves literal dot segments before routing, but not those behind a
     * {@code %2F}-encoded slash, which are only segments once the path is decoded. A path without dot segments comes
     * back unchanged, as does a container or service path and the {@code container//} form.
     */
    static String resolveDotSegments(String path) {
        String[] parts = path.split("/", 2);
        if (parts.length < 2) {
            return path;
        }
        if (parts[1].isEmpty()) {
            return path;
        }
        if (parts[1].equals("/")) {
            return path;
        }
        List<String> segments = new ArrayList<>();
        for (String segment : parts[1].split("/", -1)) {
            if (segment.equals(".")) {
                continue;
            }
            if (!segment.equals("..")) {
                segments.add(segment);
                continue;
            }
            if (segments.isEmpty()) {
                return null;
            }
            segments.removeLast();
        }
        String blob = String.join("/", segments);
        if (blob.isEmpty()) {
            return null;
        }
        return parts[0] + "/" + blob;
    }

    /**
     * Runs a write that adds or changes data under the lease monitor, unless the request's account was deleted since
     * the request arrived. The account's sweep takes the same monitor, so the check and the write are one step for it.
     */
    private Response write(AzureRequest request, Supplier<Response> operation) {
        return leaseService.exclusively(() -> {
            if (!accountGate.admits(request.storageAdmission())) {
                return StorageAccountGate.refusal().toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response response = operation.get();
            softDelete.makeWayForWritten();
            return response;
        });
    }

    private static Response normalizeDataLakeErrorResponse(Response response) {
        if (response.getMediaType() != null
                && response.getMediaType().isCompatible(MediaType.APPLICATION_JSON_TYPE)) {
            return response;
        }
        String code = response.getHeaderString("x-ms-error-code");
        if (code == null || code.isBlank()) {
            code = response.getStatus() == 404 ? "PathNotFound" : "OperationFailed";
        }
        return Response.fromResponse(response)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("x-ms-error-code", null)
                .header("x-ms-error-code", code)
                .entity(Map.of("error", Map.of(
                        "code", code,
                        "message", "The requested Data Lake operation failed.")))
                .build();
    }

    /** PUT /{container}/{blob}?comp=lease — Lease Blob (acquire/renew/change/release/break). */
    private Response leaseBlob(AzureRequest request, String containerName, String blobName) {
        // The existence check must share the lease monitor, or an acquire can
        // install a lease for a blob a concurrent delete just removed.
        return write(request, () -> {
            Optional<StoredObject> object = store.get(objKey(request.accountName(), containerName, blobName));
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            return leaseService.handleLeaseOp(request, objKey(request.accountName(), containerName, blobName),
                    isHierarchicalNamespaceEnabled(request.accountName()),
                    object.get().etag(), RFC1123_DATE_TIME.format(object.get().lastModified()));
        });
    }

    /**
     * Copy Blob ({@code Blob_StartCopyFromURL}) or Copy Blob From URL ({@code Blob_CopyFromURL}, with
     * {@code x-ms-requires-sync: true}): an unqualified PUT naming {@code x-ms-copy-source}. Put Blob From URL
     * ({@code BlockBlob_PutBlobFromUrl}) sends the same header with {@code x-ms-blob-type} and is a different
     * operation (201, content headers), served by {@link #putBlobFromUrl}.
     */
    private boolean isCopyBlob(AzureRequest request, String comp) {
        return comp == null
                && request.headers().getHeaderString("x-ms-copy-source") != null
                && request.headers().getHeaderString("x-ms-blob-type") == null;
    }

    /**
     * Put Blob From URL ({@code BlockBlob_PutBlobFromUrl}): an unqualified PUT naming {@code x-ms-copy-source} with
     * {@code x-ms-blob-type: BlockBlob}. A copy source with any other blob type has no such operation and stays
     * not implemented.
     */
    private boolean isPutBlobFromUrl(AzureRequest request, String comp) {
        return comp == null
                && hasCopySource(request)
                && "BlockBlob".equalsIgnoreCase(request.headers().getHeaderString("x-ms-blob-type"));
    }

    private static boolean hasCopySource(AzureRequest request) {
        return request.headers().getHeaderString("x-ms-copy-source") != null;
    }

    /**
     * True only for a genuine PutBlob.
     *
     * <p>Azure multiplexes many operations onto {@code PUT /{container}/{blob}}: the {@code comp}
     * values this handler does not implement (lease, snapshot, properties, tier, tags, page, ...),
     * plus CopyBlob and the Data Lake rename, which carry no {@code comp} at all
     * and are discriminated by a header. Routing any of those to {@code putBlob} replaces the blob
     * with the request body (usually empty) and answers 201, so the caller sees success while the
     * content is destroyed. Only an unqualified PUT is a PutBlob.
     */
    private boolean isPutBlob(AzureRequest request, String comp) {
        return comp == null
                && request.headers().getHeaderString("x-ms-copy-source") == null
                && request.headers().getHeaderString("x-ms-rename-source") == null;
    }

    /**
     * Set Blob Service Properties keeps the {@code <Cors>} and {@code <DeleteRetentionPolicy>} groups: a body without
     * one leaves what is stored alone, an empty {@code <Cors>} removes the rules, and a malformed body changes nothing.
     */
    private Response setBlobServiceProperties(AzureRequest request) {
        Optional<List<BlobCorsRules.CorsRule>> rules;
        Optional<BlobDeleteRetention> retention;
        try {
            String body = new String(StorageControlBody.read(request, StorageControlBody.SERVICE_PROPERTIES_LIMIT),
                    StandardCharsets.UTF_8);
            // A bodiless Set was accepted before CORS was kept, and callers rely on it; there is nothing to store.
            rules = body.isBlank() ? Optional.empty() : BlobCorsRules.parse(body);
            retention = body.isBlank() ? Optional.empty() : BlobDeleteRetention.fromXml(body);
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (BlobCorsRules.InvalidValueException | IllegalArgumentException e) {
            LOGGER.debugv("Rejecting service property for {0}: {1}", request.accountName(), e.getMessage());
            return new AzureErrorResponse("InvalidXmlNodeValue",
                    "The value for one of the XML nodes is not in the correct format.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        } catch (IOException | XMLStreamException e) {
            LOGGER.debugv("Rejecting service properties body for {0}: {1}", request.accountName(), e.getMessage());
            return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (rules.isEmpty() && retention.isEmpty()) {
            return Response.accepted().build();
        }
        String key = corsKey(request.accountName());
        return write(request, () -> {
            rules.ifPresent(cors -> store.put(key, new StoredObject(key,
                    BlobCorsRules.toXml(cors).getBytes(StandardCharsets.UTF_8), Map.of(), Instant.now(), etags.next())));
            retention.ifPresent(policy -> softDelete.set(request.accountName(), policy));
            return Response.accepted().build();
        });
    }

    private List<BlobCorsRules.CorsRule> storedCorsRules(String accountName) {
        Optional<StoredObject> stored = store.get(corsKey(accountName));
        if (stored.isEmpty()) {
            return List.of();
        }
        try {
            return BlobCorsRules.fromXml(new String(stored.get().data(), StandardCharsets.UTF_8));
        } catch (XMLStreamException e) {
            LOGGER.debugv("Ignoring unreadable stored CORS rules for {0}: {1}", accountName, e.getMessage());
            return List.of();
        }
    }

    private Response getBlobServiceProperties(String accountName) {
        XmlBuilder builder = new XmlBuilder()
            .start("StorageServiceProperties")
                .start("Logging")
                    .elem("Version", "1.0")
                    .elem("Delete", "false")
                    .elem("Read", "false")
                    .elem("Write", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("Logging")
                .start("HourMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("HourMetrics")
                .start("MinuteMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("MinuteMetrics");
        BlobCorsRules.write(builder, storedCorsRules(accountName));
        softDelete.setting(accountName).ifPresent(policy -> policy.write(builder));
        String xml = builder
                .start("StaticWebsite").elem("Enabled", "false").end("StaticWebsite")
            .end("StorageServiceProperties")
            .build();
        return Response.ok(xml, "application/xml").build();
    }

    private Response getContainer(AzureRequest request, String containerName, boolean headOnly) {
        Response authFailure = authorizeRead(request, containerName, null);
        if (authFailure != null) {
            return authFailure;
        }
        String key = nsKey(request.accountName(), containerName);
        Optional<StoredObject> container = readContainer(key);
        if (container.isEmpty()) {
            return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        String leaseKey = BlobLeaseService.containerKey(request.accountName(), containerName);
        Response leaseFailure = leaseService.validateContainerLeaseId(request, leaseKey);
        if (leaseFailure != null) {
            return leaseFailure;
        }
        Response.ResponseBuilder builder = Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(effectiveLastModified(container.get())))
                .header("ETag", effectiveEtag(container.get(), key))
                .header("x-ms-blob-public-access", container.get().metadata().get(PUBLIC_ACCESS_KEY))
                .header("x-ms-has-immutability-policy", "false")
                .header("x-ms-has-legal-hold", "false");
        if (!isStrictAnonymous(request)) {
            addUserMetadataHeaders(builder, container.get().metadata());
        }
        // Get Container Properties always reports the lease state, and strict SDK clients read it unconditionally.
        leaseService.addLeaseHeaders(builder, leaseKey);
        return builder.build();
    }

    /**
     * An anonymous request that {@code strict-storage-access} let through on a container's public access level. Learn's
     * anonymous access page says such a caller can't read container metadata, so Get Container Properties leaves out
     * the {@code x-ms-meta-*} headers. Without the switch every request is served as the account owner, as before.
     */
    private boolean isStrictAnonymous(AzureRequest request) {
        if (!config.strictStorageAccess()) {
            return false;
        }
        return request.authContext() != null && request.authContext().type() == AuthType.ANONYMOUS;
    }

    /**
     * Lease Container ({@code PUT ?restype=container&comp=lease}): the same acquire, renew, change, release and break
     * as Lease Blob, on the container's own lease. An active lease guards Delete Container; the other container
     * operations only check a lease ID they are given. The ETag and Last-Modified of the container are echoed.
     */
    private Response leaseContainer(AzureRequest request, String containerName) {
        Response authFailure = authorizeContainerLease(request, containerName);
        if (authFailure != null) {
            return authFailure;
        }
        String key = nsKey(request.accountName(), containerName);
        return write(request, () -> {
            Optional<StoredObject> container = readContainer(key);
            if (container.isEmpty()) {
                return containerNotFound();
            }
            Response conditionFailure = validateContainerDateConditions(request, container.get());
            if (conditionFailure != null) {
                return conditionFailure;
            }
            return leaseService.handleLeaseOp(request, BlobLeaseService.containerKey(request.accountName(), containerName),
                    isHierarchicalNamespaceEnabled(request.accountName()), effectiveEtag(container.get(), key),
                    RFC1123_DATE_TIME.format(effectiveLastModified(container.get())));
        });
    }

    private Response containerAcl(AzureRequest request, String containerName) {
        String method = request.method();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return getContainerAcl(request, containerName, "HEAD".equalsIgnoreCase(method));
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return setContainerAcl(request, containerName);
        }
        return notImplemented();
    }

    /** Get Container ACL: the public access level as a header and the stored access policies as the body. */
    private Response getContainerAcl(AzureRequest request, String containerName, boolean headOnly) {
        Response authFailure = refuseAnySas(request);
        if (authFailure != null) {
            return authFailure;
        }
        String key = nsKey(request.accountName(), containerName);
        Optional<StoredObject> container = readContainer(key);
        if (container.isEmpty()) {
            return containerNotFound();
        }
        Response leaseFailure = leaseService.validateContainerLeaseId(request,
                BlobLeaseService.containerKey(request.accountName(), containerName));
        if (leaseFailure != null) {
            return leaseFailure;
        }
        Map<String, String> metadata = container.get().metadata();
        String xml = metadata.getOrDefault(SIGNED_IDENTIFIERS_KEY, SignedIdentifiers.emptyXml());
        Response.ResponseBuilder builder = headOnly ? Response.ok() : Response.ok(xml, MediaType.APPLICATION_XML);
        return builder
                .header("Last-Modified", RFC1123_DATE_TIME.format(effectiveLastModified(container.get())))
                .header("ETag", effectiveEtag(container.get(), key))
                .header("x-ms-blob-public-access", metadata.get(PUBLIC_ACCESS_KEY))
                .build();
    }

    /**
     * Set Container ACL replaces both halves of the container's access policy: the public access level (no
     * {@code x-ms-blob-public-access} header, or an empty or blank one, makes the container private, a value other
     * than {@code blob} or {@code container} is refused before anything changes) and the stored access policies (an
     * empty body removes them all, which revokes every SAS signed against one). The checks run in the order a live
     * probe against Azure on 2026-12-13 showed on an account that disallows public access: a bad header value
     * ({@code 400 InvalidHeaderValue}), then the header against the account ({@code 409 PublicAccessNotPermitted}),
     * then the body ({@code 400 InvalidXmlDocument}), so an empty header with a malformed body answers 409 there.
     */
    private Response setContainerAcl(AzureRequest request, String containerName) {
        Response authFailure = refuseAnySas(request);
        if (authFailure != null) {
            return authFailure;
        }
        String publicAccess = request.headers().getHeaderString(PUBLIC_ACCESS_HEADER);
        Optional<Response> badLevel = publicAccessHeaderRefusal(publicAccess);
        if (badLevel.isPresent()) {
            return badLevel.get();
        }
        Optional<Response> notPermitted = publicAccessNotPermittedRefusal(request.accountName(), publicAccess);
        if (notPermitted.isPresent()) {
            return notPermitted.get();
        }
        List<SignedIdentifiers.SignedIdentifier> identifiers;
        try {
            identifiers = SignedIdentifiers.parse(new String(
                    StorageControlBody.read(request, StorageControlBody.ACL_LIMIT), StandardCharsets.UTF_8));
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (IOException | XMLStreamException | JacksonException e) {
            LOGGER.debugv("Rejecting container ACL body for {0}: {1}", containerName, e.getMessage());
            return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (!SignedIdentifiers.isValid(identifiers, CONTAINER_POLICY_PERMISSIONS)) {
            return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        Optional<String> level = publicAccessLevelOf(publicAccess);
        String key = nsKey(request.accountName(), containerName);
        return write(request, () -> {
            Optional<StoredObject> current = readContainer(key);
            if (current.isEmpty()) {
                return containerNotFound();
            }
            Response conditionFailure = validateContainerDateConditions(request, current.get());
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateContainerLeaseId(request,
                    BlobLeaseService.containerKey(request.accountName(), containerName));
            if (leaseFailure != null) {
                return leaseFailure;
            }
            Map<String, String> metadata = new HashMap<>(current.get().metadata());
            metadata.remove(PUBLIC_ACCESS_KEY);
            metadata.remove(SIGNED_IDENTIFIERS_KEY);
            level.ifPresent(value -> metadata.put(PUBLIC_ACCESS_KEY, value));
            if (!identifiers.isEmpty()) {
                metadata.put(SIGNED_IDENTIFIERS_KEY, SignedIdentifiers.toXml(identifiers));
            }
            Instant now = Instant.now();
            String etag = etags.next();
            store.put(key, new StoredObject(current.get().key(), current.get().data(), metadata, now, etag));
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response containerMetadata(AzureRequest request, String containerName) {
        String method = request.method();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return getContainerMetadata(request, containerName);
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return setContainerMetadata(request, containerName);
        }
        return notImplemented();
    }

    /**
     * Get Container Metadata: the user metadata as {@code x-ms-meta-*} headers with the ETag and Last-Modified, and no
     * body. A lease ID, when sent, must name the container's active lease.
     */
    private Response getContainerMetadata(AzureRequest request, String containerName) {
        Response authFailure = authorizeAccountSasOnly(request, containerName, false);
        if (authFailure != null) {
            return authFailure;
        }
        String key = nsKey(request.accountName(), containerName);
        Optional<StoredObject> container = readContainer(key);
        if (container.isEmpty()) {
            return containerNotFound();
        }
        Response leaseFailure = leaseService.validateContainerLeaseId(request,
                BlobLeaseService.containerKey(request.accountName(), containerName));
        if (leaseFailure != null) {
            return leaseFailure;
        }
        Response.ResponseBuilder builder = Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(effectiveLastModified(container.get())))
                .header("ETag", effectiveEtag(container.get(), key));
        addUserMetadataHeaders(builder, container.get().metadata());
        return builder.build();
    }

    /**
     * Set Container Metadata replaces all of the container's user metadata with the request's {@code x-ms-meta-*}
     * headers (none clears it) and gives the container a new ETag and Last-Modified. Of the conditional headers Learn
     * lists only {@code If-Modified-Since} for it, so the others are not evaluated. A lease ID, when sent, must name
     * the container's active lease; an active lease does not require one.
     */
    private Response setContainerMetadata(AzureRequest request, String containerName) {
        Response authFailure = authorizeAccountSasOnly(request, containerName, true);
        if (authFailure != null) {
            return authFailure;
        }
        List<Map.Entry<String, String>> entries = ContainerMetadata.fromHeaders(request);
        Optional<AzureErrorResponse> invalid = ContainerMetadata.refusal(entries);
        if (invalid.isPresent()) {
            return invalid.get().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        String key = nsKey(request.accountName(), containerName);
        return write(request, () -> {
            Optional<StoredObject> current = readContainer(key);
            if (current.isEmpty()) {
                return containerNotFound();
            }
            Response conditionFailure = validateIfModifiedSince(request, current.get());
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateContainerLeaseId(request,
                    BlobLeaseService.containerKey(request.accountName(), containerName));
            if (leaseFailure != null) {
                return leaseFailure;
            }
            Map<String, String> metadata = new HashMap<>(current.get().metadata());
            replaceUserMetadata(metadata, ContainerMetadata.toMap(entries));
            Instant now = Instant.now();
            String etag = etags.next();
            store.put(key, new StoredObject(current.get().key(), current.get().data(), metadata, now, etag));
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    /** Swaps the user metadata in a stored record's metadata for {@code userMetadata}, leaving every other key. */
    private static void replaceUserMetadata(Map<String, String> stored, Map<String, String> userMetadata) {
        stored.keySet().removeIf(name -> name.startsWith(USER_METADATA_PREFIX));
        userMetadata.forEach((name, value) -> stored.put(USER_METADATA_PREFIX + name, value));
    }

    /**
     * Get and Set Container ACL take no SAS of any kind: Learn's pages for both authorize them with Microsoft Entra ID
     * or Shared Key only, and the account SAS operation table has no row for them. A live probe against Azure on
     * 2026-12-13 refused an account SAS, even {@code ss=b srt=c sp=rwdl}, with
     * {@code 403 AuthorizationPermissionMismatch} on both (Azurite answers AuthorizationFailure there), and a service
     * or user delegation SAS with {@code 403 AuthorizationFailure}.
     */
    private static Response refuseAnySas(AzureRequest request) {
        Optional<StorageSasToken> token = storageSas(request);
        if (token.isEmpty()) {
            return null;
        }
        if (token.get().isAccountSas()) {
            return StorageAccessRefusal.permissionMismatch().toXml();
        }
        return BlobAccessGate.authorizationFailure();
    }

    /**
     * Only the account owner manages a container's metadata, so a service or user delegation SAS grants neither Get
     * nor Set Container Metadata (Learn: "account SAS only"). An account SAS needs the read or write permission at the
     * container level ({@code srt=c}).
     */
    private Response authorizeAccountSasOnly(AzureRequest request, String containerName, boolean write) {
        Optional<StorageSasToken> token = storageSas(request);
        if (token.isEmpty()) {
            return null;
        }
        if (!token.get().isAccountSas()) {
            return BlobAccessGate.authorizationFailure();
        }
        if (write) {
            return authorizeWrite(request, containerName, null);
        }
        return authorizeRead(request, containerName, null);
    }

    /**
     * Lease Container takes an account SAS only (Learn's Lease Container page): {@code ss=b}, {@code srt=c} and Write
     * ({@code w}), or for a break from version 2017-07-29 Write or Delete ({@code d}), the rule
     * {@code strict-storage-access} applies before the request gets here. A service or user delegation SAS gets
     * AuthorizationFailure, as in Azurite.
     */
    private Response authorizeContainerLease(AzureRequest request, String containerName) {
        Optional<StorageSasToken> token = storageSas(request);
        if (token.isEmpty()) {
            return null;
        }
        if (!token.get().isAccountSas()) {
            return BlobAccessGate.authorizationFailure();
        }
        String[] permissions = BlobAccessGate.leasePermissions(request, token.get());
        return sasAuthorization.authorizeAccountSas(request, containerName, null, token.get(), permissions)
                .orElse(null);
    }

    /** Setting a public access level on a container of an account whose {@code allowBlobPublicAccess} is false. */
    private static Response publicAccessNotPermitted() {
        return new AzureErrorResponse("PublicAccessNotPermitted", "Public access is not permitted on this storage account.")
                .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
    }

    private static Response containerNotFound() {
        return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
    }

    private Response createContainer(AzureRequest request, String containerName) {
        Response authFailure = authorizeCreate(request, containerName, null);
        if (authFailure != null) {
            return authFailure;
        }
        String publicAccess = request.headers().getHeaderString(PUBLIC_ACCESS_HEADER);
        Optional<Response> badLevel = publicAccessHeaderRefusal(publicAccess);
        if (badLevel.isPresent()) {
            return badLevel.get();
        }
        Optional<Response> notPermitted = publicAccessNotPermittedRefusal(request.accountName(), publicAccess);
        if (notPermitted.isPresent()) {
            return notPermitted.get();
        }
        List<Map.Entry<String, String>> entries = ContainerMetadata.fromHeaders(request);
        Optional<AzureErrorResponse> invalid = ContainerMetadata.refusal(entries);
        if (invalid.isPresent()) {
            return invalid.get().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        Map<String, String> userMetadata = ContainerMetadata.toMap(entries);
        String key = nsKey(request.accountName(), containerName);
        // Check-and-create must share the lease monitor, or a create that
        // observed absence can re-put the sentinel after a concurrent deletion
        // sweep (resurrecting the container after DELETE answered 202), and
        // two concurrent creates can both answer 201.
        return write(request, () -> {
            if (store.get(key).isPresent()) {
                return new AzureErrorResponse("ContainerAlreadyExists", "The specified container already exists.")
                        .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
            }
            StoredObject container = newContainerRecord(publicAccess, userMetadata);
            store.put(key, container);
            return Response.status(Response.Status.CREATED)
                    .header("Last-Modified", RFC1123_DATE_TIME.format(container.lastModified()))
                    .header("ETag", container.etag())
                    .build();
        });
    }

    private Response deleteContainer(AzureRequest request, String containerName) {
        Response authFailure = authorizeDelete(request, containerName, null);
        if (authFailure != null) {
            return authFailure;
        }
        // The lease check and the sweep are one step under the lease monitor (re-entrant), so no acquire lands
        // between them.
        return leaseService.exclusively(() -> {
            Optional<StoredObject> container = readContainer(nsKey(request.accountName(), containerName));
            if (container.isEmpty()) {
                return containerNotFound();
            }
            Response conditionFailure = validateContainerDateConditions(request, container.get());
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateContainerDelete(request,
                    BlobLeaseService.containerKey(request.accountName(), containerName));
            if (leaseFailure != null) {
                return leaseFailure;
            }
            removeContainer(request.accountName(), containerName);
            return Response.status(Response.Status.ACCEPTED).build();
        });
    }

    /**
     * The blobs of a container whose names start with {@code prefix} (the whole container when it is null), by
     * name, as List Blobs sees them, for services that read blobs in-process. A Data Lake account's directories are
     * among them, marked {@link ListedBlob#directory()}. Uncommitted blocks and snapshots are not. The returned
     * listing holds no content: read it one blob at a time with {@link #readBlob}.
     */
    public List<ListedBlob> listBlobs(String accountName, String containerName, String prefix) {
        List<ListedBlob> blobs = new ArrayList<>();
        for (StoredObject blob : scanBlobs(accountName, containerName, prefix == null ? "" : prefix)) {
            blobs.add(new ListedBlob(blob.metadata().getOrDefault("Name", blob.key()),
                    blob.data() == null ? 0 : blob.data().length,
                    usableContentType(blob.metadata().get("Content-Type")), blob.metadata().get("Content-MD5"),
                    Collections.unmodifiableMap(userMetadata(blob.metadata())), blob.lastModified(), blob.etag(),
                    "directory".equals(blob.metadata().get(DATALAKE_RESOURCE_TYPE_KEY))));
        }
        blobs.sort(Comparator.comparing(ListedBlob::name));
        return blobs;
    }

    /**
     * A copy of one blob's current content, so a caller cannot change what is stored; empty when there is no such
     * blob. A blob written or deleted after a listing named it reads as it is now.
     */
    public Optional<byte[]> readBlob(String accountName, String containerName, String blobName) {
        return store.get(objKey(accountName, containerName, blobName))
                .map(blob -> blob.data() == null ? new byte[0] : blob.data().clone());
    }

    /**
     * A blob as {@link #listBlobs} names it: its properties, without content.
     *
     * @param contentType the content type List Blobs reports
     * @param contentMd5  the Content-MD5 property, base64, or null when the blob has none
     * @param metadata    the user metadata ({@code x-ms-meta-*} names, lowercased), unmodifiable
     * @param directory   whether it is a Data Lake directory rather than a file
     */
    public record ListedBlob(String name, long size, String contentType, String contentMd5,
                             Map<String, String> metadata, Instant lastModified, String etag, boolean directory) {}

    /** The blobs whose names start with {@code prefix}, in store order: List Blobs sorts after grouping them. */
    private List<StoredObject> scanBlobs(String accountName, String containerName, String prefix) {
        String keyPrefix = objKey(accountName, containerName, prefix);
        return store.scan(k -> k.startsWith(keyPrefix));
    }

    /**
     * {@code If-Modified-Since} and {@code If-Unmodified-Since} on Lease Container and Delete Container, checked
     * against the container's Last-Modified to the second: {@code 412 ConditionNotMet} when one fails. A date that
     * does not parse is no condition.
     */
    private static Response validateContainerDateConditions(AzureRequest request, StoredObject container) {
        Instant lastModified = effectiveLastModified(container).truncatedTo(ChronoUnit.SECONDS);
        Optional<Instant> modifiedSince = httpDate(request.headers().getHeaderString(HttpHeaders.IF_MODIFIED_SINCE));
        if (modifiedSince.isPresent() && !lastModified.isAfter(modifiedSince.get())) {
            return containerConditionNotMet();
        }
        Optional<Instant> unmodifiedSince =
                httpDate(request.headers().getHeaderString(HttpHeaders.IF_UNMODIFIED_SINCE));
        if (unmodifiedSince.isPresent() && lastModified.isAfter(unmodifiedSince.get())) {
            return containerConditionNotMet();
        }
        return null;
    }

    /** {@code If-Modified-Since} alone, for Set Container Metadata: {@code 412 ConditionNotMet} when it fails. */
    private static Response validateIfModifiedSince(AzureRequest request, StoredObject container) {
        Instant lastModified = effectiveLastModified(container).truncatedTo(ChronoUnit.SECONDS);
        Optional<Instant> modifiedSince = httpDate(request.headers().getHeaderString(HttpHeaders.IF_MODIFIED_SINCE));
        if (modifiedSince.isPresent() && !lastModified.isAfter(modifiedSince.get())) {
            return containerConditionNotMet();
        }
        return null;
    }

    private static Response containerConditionNotMet() {
        return new AzureErrorResponse("ConditionNotMet",
                "The condition specified using HTTP conditional header(s) is not met.")
                .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
    }

    /** Whether {@code containerName} exists in {@code accountName}, for the ARM container resource. */
    public boolean containerExists(String accountName, String containerName) {
        return store.get(nsKey(accountName, containerName)).isPresent();
    }

    /** The outcome of a container delete through ARM. */
    public enum ContainerDeletion { DELETED, NOT_FOUND, LEASED }

    /**
     * Deletes a container and everything in it, as Delete Container does, for the ARM container resource. ARM sends
     * no lease ID, so a container with an active lease (leased or breaking) is kept.
     */
    public ContainerDeletion deleteContainer(String accountName, String containerName) {
        // The checks and the delete are one step under the lease monitor (re-entrant), so of two overlapping
        // deletes only one finds the container and answers that it removed it, and no acquire lands in between.
        AtomicReference<ContainerDeletion> outcome = new AtomicReference<>(ContainerDeletion.NOT_FOUND);
        leaseService.exclusively(() -> {
            if (!containerExists(accountName, containerName)) {
                return;
            }
            if (leaseService.hasActiveContainerLease(BlobLeaseService.containerKey(accountName, containerName))) {
                outcome.set(ContainerDeletion.LEASED);
                return;
            }
            removeContainer(accountName, containerName);
            outcome.set(ContainerDeletion.DELETED);
        });
        return outcome.get();
    }

    /**
     * Deletes every container of the account and everything in them, for a storage account delete: Azure deletes
     * all of a deleted account's data. A container's lease does not keep it, as nothing of the account is left.
     */
    public void deleteContainers(String accountName) {
        leaseService.exclusively(() -> {
            for (String containerName : containerNames(accountName)) {
                removeContainer(accountName, containerName);
            }
        });
    }

    private void removeContainer(String accountName, String containerName) {
        // The sweep runs under the lease monitor so no lease op or guarded
        // write can interleave and resurrect blob or lease state mid-deletion.
        // The record goes last, so a sweep that throws leaves it for a retry to find.
        leaseService.exclusively(() -> {
            String objPrefix = accountName + "/" + containerName + "/";
            String blkPrefix = BLK_PREFIX + objPrefix;
            String snapshotPrefix = SNAPSHOT_PREFIX + objPrefix;
            String versionPrefix = BlobVersions.PREFIX + objPrefix;
            String appendPrefix = DATALAKE_APPEND_PREFIX + objPrefix;
            store.keys().stream()
                    .filter(k -> k.startsWith(objPrefix) || k.startsWith(blkPrefix)
                            || k.startsWith(snapshotPrefix) || k.startsWith(versionPrefix)
                            || k.startsWith(appendPrefix) || softDelete.isIn(k, objPrefix))
                    .toList()
                    .forEach(store::delete);
            leaseService.onContainerDeleted(objPrefix);
            store.delete(nsKey(accountName, containerName));
        });
    }

    private Response listContainers(AzureRequest request) {
        Response authFailure = authorizeList(request, null);
        if (authFailure != null) {
            return authFailure;
        }
        String prefix = request.queryParams().getOrDefault("prefix", "");
        String nsFilter = NS_PREFIX + request.accountName() + "/" + prefix;
        boolean withMetadata = includes(request.queryParams().get("include"), "metadata");

        List<BlobModels.ContainerItem> containers = store.keys().stream()
                .filter(k -> k.startsWith(nsFilter))
                .flatMap(k -> readContainer(k).map(container -> listedContainer(request.accountName(), k, container,
                                withMetadata)).stream())
                .collect(Collectors.toList());

        BlobModels.ContainerListResponse response = new BlobModels.ContainerListResponse(
                "http://localhost:4577/" + request.accountName(),
                prefix, "", 1000, containers, ""
        );

        return Response.ok(XmlUtils.toXml(response)).type(MediaType.APPLICATION_XML).build();
    }

    /** A listed container, with its user metadata when {@code withMetadata} (List Containers' {@code include=metadata}). */
    private BlobModels.ContainerItem listedContainer(String accountName, String key, StoredObject container,
                                                     boolean withMetadata) {
        String name = key.substring(NS_PREFIX.length() + accountName.length() + 1);
        BlobLeaseService.LeaseView lease = leaseService.leaseView(BlobLeaseService.containerKey(accountName, name));
        return new BlobModels.ContainerItem(name, new BlobModels.ContainerProperties(
                RFC1123_DATE_TIME.format(effectiveLastModified(container)),
                effectiveEtag(container, key),
                lease.status(), lease.state(), lease.duration(),
                container.metadata().get(PUBLIC_ACCESS_KEY)),
                withMetadata ? userMetadata(container.metadata()) : null);
    }

    private Response putBlob(AzureRequest request, String containerName, String blobName) {
        try {
            byte[] data = request.bodyStream().readAllBytes();
            return write(request, () -> {
                // Create-vs-write is classified from blob existence, so the
                // classification must read the same snapshot the mutation
                // uses: outside the monitor, a create-only SAS that observed
                // absence could overwrite a concurrently created blob.
                Optional<StoredObject> existing = store.get(objKey(request.accountName(), containerName, blobName));
                Response authFailure = existing.isPresent()
                        ? authorizeWrite(request, containerName, blobName)
                        : authorizeCreate(request, containerName, blobName);
                if (authFailure != null) {
                    return authFailure;
                }
                if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                    return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                            .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
                }

                String blobType = requestedBlobType(request);
                Response destinationFailure =
                        validateBlobDestination(request, containerName, blobName, existing, blobType);
                if (destinationFailure != null) {
                    return destinationFailure;
                }

                Map<String, String> metadata = new HashMap<>();
                metadata.put("BlobType", blobType);
                Response tierFailure = applyAccessTier(request, metadata, existing, false);
                if (tierFailure != null) {
                    return tierFailure;
                }
                addBlobHttpProperties(request, metadata, true);
                String dataLakeResourceType = request.queryParams().get("resource");
                if ("file".equals(dataLakeResourceType) || "directory".equals(dataLakeResourceType)) {
                    metadata.put("DataLakeResourceType", dataLakeResourceType);
                }
                if ("directory".equals(dataLakeResourceType)
                        && isHierarchicalNamespaceEnabled(request.accountName())) {
                    metadata.put(USER_METADATA_PREFIX + "hdi_isfolder", "true");
                }
                metadata.put("Name", blobName);
                metadata.put(CREATION_TIME_KEY, createdOn(existing).toString());
                metadata.putAll(readUserMetadata(request));
                Response tagFailure = applyRequestTags(request, metadata);
                if (tagFailure != null) {
                    return tagFailure;
                }
                String customerProvidedKeySha256 =
                        request.headers().getHeaderString("x-ms-encryption-key-sha256");
                if (customerProvidedKeySha256 != null) {
                    metadata.put(CUSTOMER_PROVIDED_KEY_SHA256, customerProvidedKeySha256);
                }

                String etag = etags.next();
                StoredObject written = versions.write(request.accountName(),
                        objKey(request.accountName(), containerName, blobName), existing,
                        new StoredObject(blobName, data, metadata, Instant.now(), etag), Set.of());
                if ("file".equals(dataLakeResourceType)) {
                    clearDataLakeAppendChunks(request.accountName(), containerName, blobName);
                }

                return Response.status(Response.Status.CREATED)
                        .header("Last-Modified", RFC1123_DATE_TIME.format(Instant.now()))
                        .header("ETag", etag)
                        .header(VERSION_ID_HEADER, BlobVersions.idOf(written))
                        .header("x-ms-request-server-encrypted", "true")
                        .header("Content-Length", 0)
                        .build();
            });
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    /**
     * The destination checks Put Blob and Put Blob From URL share, under the lease monitor: the request's
     * conditions, then the lease, then the create-only conflict, then the type of its versions. A create-only write
     * ({@code If-None-Match: *}) over an existing blob answers 409 after the lease check, as Azure does.
     */
    private Response validateBlobDestination(AzureRequest request, String containerName, String blobName,
                                             Optional<StoredObject> existing, String blobType) {
        String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
        boolean createOnly = existing.isPresent() && ifNoneMatch != null && "*".equals(ifNoneMatch.trim());
        if (!createOnly) {
            Response conditionFailure = validateBlobConditions(request, existing);
            if (conditionFailure != null) {
                return conditionFailure;
            }
        }
        Response leaseFailure = leaseService.validateWrite(request,
                objKey(request.accountName(), containerName, blobName));
        if (leaseFailure != null) {
            return leaseFailure;
        }
        if (createOnly) {
            return new AzureErrorResponse("BlobAlreadyExists", "The specified blob already exists.")
                    .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
        }
        if (!versions.accepts(request.accountName(), objKey(request.accountName(), containerName, blobName), existing,
                blobType)) {
            return invalidBlobType().toXmlResponse(Response.Status.CONFLICT.getStatusCode());
        }
        return null;
    }

    private static String requestedBlobType(AzureRequest request) {
        String blobType = request.headers().getHeaderString("x-ms-blob-type");
        return blobType != null ? blobType : "BlockBlob";
    }

    private static AzureErrorResponse invalidBlobType() {
        return new AzureErrorResponse("InvalidBlobType", "The blob type is invalid for this operation.");
    }

    /**
     * PUT /{container}/{blob} with {@code x-ms-copy-source} and {@code x-ms-blob-type: BlockBlob}: Put Blob From URL
     * ({@code BlockBlob_PutBlobFromUrl}). Writes a block blob holding the source's bytes, with Put Blob's
     * destination rules, and answers 201. As Azurite does: the content properties are the source's unless
     * {@code x-ms-copy-source-blob-properties: false}, and an {@code x-ms-blob-*} request header sets its own
     * property either way, the request's {@code Content-Type} being only a fallback; metadata on the request
     * replaces the source's, and none copies it; tags are the request's, or the source's with
     * {@code x-ms-copy-source-tag-option: COPY}.
     */
    private Response putBlobFromUrl(AzureRequest request, String containerName, String blobName) {
        if (hasBody(request)) {
            return invalidHeaderValue();
        }
        boolean copySourceTags = "COPY".equalsIgnoreCase(
                request.headers().getHeaderString("x-ms-copy-source-tag-option"));
        if (copySourceTags && request.headers().getHeaderString(BlobTags.HEADER) != null) {
            return new AzureErrorResponse("BothUserTagsAndSourceTagsCopyPresentException",
                    "x-ms-tags header must not be present with x-ms-copy-source-tag-option as COPY.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        return write(request, () -> {
            Optional<StoredObject> existing = store.get(objKey(request.accountName(), containerName, blobName));
            Response authFailure = existing.isPresent()
                    ? authorizeWrite(request, containerName, blobName)
                    : authorizeCreate(request, containerName, blobName);
            if (authFailure != null) {
                return authFailure;
            }
            if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            CopySourceRead read = readCopySource(request, false);
            if (read.failure() != null) {
                return read.failure();
            }
            StoredObject source = read.source();
            byte[] data = Arrays.copyOf(source.data(), source.data().length);
            String contentMd5 = md5Base64(data);
            String expectedMd5 = request.headers().getHeaderString("x-ms-source-content-md5");
            if (expectedMd5 == null) {
                expectedMd5 = request.headers().getHeaderString("x-ms-blob-content-md5");
            }
            Response md5Failure = validateMd5(expectedMd5, contentMd5);
            if (md5Failure != null) {
                return md5Failure;
            }
            Response destinationFailure =
                    validateBlobDestination(request, containerName, blobName, existing, "BlockBlob");
            if (destinationFailure != null) {
                return destinationFailure;
            }

            Map<String, String> metadata = new HashMap<>();
            metadata.put("BlobType", "BlockBlob");
            Response tierFailure = applyAccessTier(request, metadata, existing, false);
            if (tierFailure != null) {
                return tierFailure;
            }
            boolean copyProperties = !"false".equalsIgnoreCase(
                    request.headers().getHeaderString("x-ms-copy-source-blob-properties"));
            Map<String, String> sourceProperties = copyProperties ? source.metadata() : Map.of();
            String contentType = request.headers().getHeaderString("x-ms-blob-content-type");
            if (contentType == null) {
                contentType = sourceProperties.get("Content-Type");
            }
            if (contentType == null) {
                contentType = request.headers().getHeaderString(HttpHeaders.CONTENT_TYPE);
            }
            metadata.put("Content-Type", usableContentType(contentType));
            BLOB_HTTP_PROPERTY_HEADERS.forEach((requestHeader, property) -> {
                String value = request.headers().getHeaderString(requestHeader);
                if (value == null) {
                    value = sourceProperties.get(property);
                }
                if (value != null) {
                    metadata.put(property, value);
                }
            });
            // The stored MD5 is the one computed over the copied bytes, which the check above matched.
            metadata.put("Content-MD5", contentMd5);
            metadata.put("Name", blobName);
            metadata.put(CREATION_TIME_KEY, createdOn(existing).toString());
            Map<String, String> requestMetadata = readUserMetadata(request);
            if (requestMetadata.isEmpty()) {
                source.metadata().forEach((key, value) -> {
                    if (key.startsWith(USER_METADATA_PREFIX)) {
                        metadata.put(key, value);
                    }
                });
            } else {
                metadata.putAll(requestMetadata);
            }
            if (copySourceTags) {
                BlobTags.store(metadata, BlobTags.of(source.metadata()));
            } else {
                Response tagFailure = applyRequestTags(request, metadata);
                if (tagFailure != null) {
                    return tagFailure;
                }
            }
            String customerProvidedKeySha256 = request.headers().getHeaderString("x-ms-encryption-key-sha256");
            if (customerProvidedKeySha256 != null) {
                metadata.put(CUSTOMER_PROVIDED_KEY_SHA256, customerProvidedKeySha256);
            }

            Instant now = Instant.now();
            String etag = etags.next();
            StoredObject written = versions.write(request.accountName(),
                    objKey(request.accountName(), containerName, blobName), existing,
                    new StoredObject(blobName, data, metadata, now, etag), Set.of());
            // As Copy Blob does: appends staged against the old blob must not be flushed into the new one.
            clearDataLakeAppendChunks(request.accountName(), containerName, blobName);

            return Response.status(Response.Status.CREATED)
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .header(VERSION_ID_HEADER, BlobVersions.idOf(written))
                    .header("Content-MD5", contentMd5)
                    .header("x-ms-request-server-encrypted", "true")
                    .header("Content-Length", 0)
                    .build();
        });
    }

    /**
     * PUT /{container}/{blob} with {@code x-ms-copy-source}: Copy Blob, or Copy Blob From URL when
     * {@code x-ms-requires-sync: true} is sent. Both answer {@code 202 Accepted}, the only status the spec
     * declares for either; the emulator copies at once, so the copy status is already {@code success}.
     *
     * <p>Only intra-emulator copies are supported: the source ({@link CopySource}) must name a blob, or a
     * snapshot of one, held by this handler, in any account.</p>
     */
    private Response copyBlob(AzureRequest request, String containerName, String blobName) {
        Optional<CopySource> parsedSource =
                CopySource.parse(request.headers().getHeaderString("x-ms-copy-source"));
        if (parsedSource.isEmpty()) {
            return invalidHeaderValue();
        }
        CopySource copySource = parsedSource.get();
        boolean fromUrl = "true".equalsIgnoreCase(request.headers().getHeaderString("x-ms-requires-sync"));
        // Copy Blob From URL copies past an HTTPS-only source SAS on an http source (live probe 2026-12-14);
        // asynchronous Copy Blob was not probed and keeps the check.
        Response sourceAccess = authorizeCopySource(request, copySource, fromUrl, !fromUrl);
        if (sourceAccess != null) {
            return sourceAccess;
        }

        return write(request, () -> {
            // As Put Blob does: a new destination needs create permission, an existing one write permission.
            Optional<StoredObject> existing = store.get(
                    objKey(request.accountName(), containerName, blobName));
            Response authFailure = existing.isPresent()
                    ? authorizeWrite(request, containerName, blobName)
                    : authorizeCreate(request, containerName, blobName);
            if (authFailure != null) {
                return authFailure;
            }

            // Validate destination container exists
            if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                return new AzureErrorResponse("ContainerNotFound",
                        "The specified container does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            Optional<StoredObject> sourceObject = storedCopySource(copySource);
            if (sourceObject.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound",
                        "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response sourceConditionFailure = validateSourceConditions(request, sourceObject.get());
            if (sourceConditionFailure != null) {
                return sourceConditionFailure;
            }

            // Validate conditions on the destination
            Response conditionFailure = validateBlobConditions(request, existing);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateWrite(request,
                    objKey(request.accountName(), containerName, blobName));
            if (leaseFailure != null) {
                return leaseFailure;
            }

            StoredObject source = sourceObject.get();
            String sourceType = source.metadata().getOrDefault("BlobType", "BlockBlob");
            if ((existing.isPresent()
                    && !sourceType.equalsIgnoreCase(existing.get().metadata().getOrDefault("BlobType", "BlockBlob")))
                    || !versions.accepts(request.accountName(),
                            objKey(request.accountName(), containerName, blobName), existing, sourceType)) {
                return invalidBlobType().toXmlResponse(Response.Status.CONFLICT.getStatusCode());
            }

            // Build destination metadata: if the request carries x-ms-meta-* headers,
            // use those; otherwise copy metadata from the source.
            Map<String, String> destMeta = new HashMap<>();
            // Carry over structural metadata from the source
            source.metadata().forEach((key, value) -> {
                if (!key.startsWith(USER_METADATA_PREFIX) && !BlobTags.METADATA_KEY.equals(key)) {
                    destMeta.put(key, value);
                }
            });
            destMeta.remove(ACCESS_TIER_KEY);
            destMeta.remove(ACCESS_TIER_CHANGE_TIME_KEY);
            Response tierFailure = applyAccessTier(request, destMeta, existing, false);
            if (tierFailure != null) {
                return tierFailure;
            }
            Map<String, String> requestMeta = readUserMetadata(request);
            if (requestMeta.isEmpty()) {
                // No user metadata on request — copy from source
                source.metadata().forEach((key, value) -> {
                    if (key.startsWith(USER_METADATA_PREFIX)) {
                        destMeta.put(key, value);
                    }
                });
            } else {
                destMeta.putAll(requestMeta);
            }
            destMeta.put("Name", blobName);
            destMeta.put(CREATION_TIME_KEY, createdOn(existing).toString());
            // Tags are the request's, as Azurite sets them; Copy Blob From URL may keep the source's instead.
            boolean copySourceTags = "true".equalsIgnoreCase(request.headers().getHeaderString("x-ms-requires-sync"))
                    && "COPY".equalsIgnoreCase(request.headers().getHeaderString("x-ms-copy-source-tag-option"));
            if (copySourceTags) {
                BlobTags.store(destMeta, BlobTags.of(source.metadata()));
            } else {
                Response tagFailure = applyRequestTags(request, destMeta);
                if (tagFailure != null) {
                    return tagFailure;
                }
            }

            Instant now = Instant.now();
            String etag = etags.next();
            String copyId = UUID.randomUUID().toString();
            StoredObject written = versions.write(request.accountName(),
                    objKey(request.accountName(), containerName, blobName), existing,
                    new StoredObject(blobName,
                            Arrays.copyOf(source.data(), source.data().length),
                            destMeta, now, etag), Set.of());
            // As Put Blob does: appends staged against the old blob must not be flushed into the copy.
            clearDataLakeAppendChunks(request.accountName(), containerName, blobName);

            Response.ResponseBuilder rb = Response.status(Response.Status.ACCEPTED)
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .header(VERSION_ID_HEADER, BlobVersions.idOf(written))
                    .header("x-ms-copy-id", copyId)
                    .header("x-ms-copy-status", "success")
                    .header("x-ms-request-server-encrypted", "true")
                    .header("Content-Length", 0);
            return rb.build();
        });
    }

    /**
     * Reads the source of Put Blob From URL or Put Block From URL, under the lease monitor: the source must be a
     * blob, or a snapshot of one, held by this handler, and the request's {@code x-ms-source-if-*} conditions must
     * hold for it. Failures take the answers Azurite gives these two operations: a source that cannot be read is
     * {@code CannotVerifyCopySource} with the status the read got, a failed source condition is
     * {@code 412 SourceConditionNotMet}. Under {@code strict-storage-access} a private source named with no source
     * credential is Azure's {@code 401}, not Azurite's 403 ({@link #authorizeFromUrlCopySourceWithoutSas}).
     *
     * @param checksSourceProtocol whether the source SAS's {@code spr} must admit the source's scheme: true for Put
     *                             Block From URL only ({@link #copySourceProtocolRefused})
     */
    private CopySourceRead readCopySource(AzureRequest request, boolean checksSourceProtocol) {
        Optional<CopySource> parsedSource =
                CopySource.parse(request.headers().getHeaderString("x-ms-copy-source"));
        if (parsedSource.isEmpty()) {
            return CopySourceRead.failed(invalidHeaderValue());
        }
        CopySource copySource = parsedSource.get();
        Response sourceAccess = authorizeCopySource(request, copySource, true, checksSourceProtocol);
        if (sourceAccess != null) {
            return CopySourceRead.failed(sourceAccess);
        }
        Optional<StoredObject> sourceObject = storedCopySource(copySource);
        if (sourceObject.isEmpty()) {
            return CopySourceRead.failed(cannotVerifyCopySource(Response.Status.NOT_FOUND.getStatusCode(),
                    "The specified resource does not exist."));
        }
        // A source written with a customer-provided key is read only with that key, which these operations take in
        // x-ms-source-encryption-key (service version 2026-02-06 on). The read it fails is the source's, so a refusal
        // is CannotVerifyCopySource with that read's status; a malformed key is the request's own header error.
        Response sourceKeyFailure = validateCustomerProvidedKey(sourceObject.get(),
                request.headers().getHeaderString("x-ms-source-encryption-key"),
                request.headers().getHeaderString("x-ms-source-encryption-key-sha256"));
        if (sourceKeyFailure != null) {
            return CopySourceRead.failed(sourceKeyFailure.getStatus() == Response.Status.CONFLICT.getStatusCode()
                    ? cannotVerifyCopySource(sourceKeyFailure.getStatus(),
                            "The customer specified encryption on the request does not match the copy source's.")
                    : sourceKeyFailure);
        }
        Response sourceConditionFailure = validateSourceConditions(request, sourceObject.get());
        if (sourceConditionFailure != null) {
            return CopySourceRead.failed(sourceConditionFailure);
        }
        return new CopySourceRead(sourceObject.get(), null);
    }

    /** The blob, snapshot or version a copy source names, if this handler holds it. */
    private Optional<StoredObject> storedCopySource(CopySource copySource) {
        return findBlob(copySource.account(), copySource.container(), copySource.blob(),
                copySource.snapshot(), copySource.versionId());
    }

    /** A copy source looked up for a copy: the stored source, or the answer that ends the request. */
    private record CopySourceRead(StoredObject source, Response failure) {
        static CopySourceRead failed(Response failure) {
            return new CopySourceRead(null, failure);
        }
    }

    /**
     * The {@code x-ms-source-if-*} conditions of a copy, evaluated against its source. A date that does not parse
     * is ignored, as HTTP ignores an invalid conditional date; the comparison is to the second, the precision of
     * the {@code Last-Modified} the source is served with.
     */
    private static Response validateSourceConditions(AzureRequest request, StoredObject source) {
        String ifMatch = request.headers().getHeaderString("x-ms-source-if-match");
        String ifNoneMatch = request.headers().getHeaderString("x-ms-source-if-none-match");
        Instant lastModified = source.lastModified().truncatedTo(ChronoUnit.SECONDS);
        Optional<Instant> ifModifiedSince = httpDate(request.headers().getHeaderString("x-ms-source-if-modified-since"));
        Optional<Instant> ifUnmodifiedSince =
                httpDate(request.headers().getHeaderString("x-ms-source-if-unmodified-since"));
        boolean met = (ifMatch == null || etagMatches(ifMatch, source.etag()))
                && (ifNoneMatch == null || !etagMatches(ifNoneMatch, source.etag()))
                && ifModifiedSince.map(lastModified::isAfter).orElse(true)
                && ifUnmodifiedSince.map(since -> !lastModified.isAfter(since)).orElse(true);
        return met ? null : new AzureErrorResponse("SourceConditionNotMet",
                "The source condition specified using HTTP conditional header(s) is not met.")
                .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
    }

    /** A conditional date in any of the three HTTP-date forms (RFC 9110 5.6.7), empty when it is in none. */
    private static Optional<Instant> httpDate(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String trimmed = value.trim();
        for (DateTimeFormatter format : List.of(RFC1123_DATE_TIME, RFC850_DATE_TIME, ASCTIME_DATE_TIME)) {
            try {
                return Optional.of(Instant.from(format.parse(trimmed)));
            } catch (DateTimeException ignored) {
                // Not this form; the next one is tried.
            }
        }
        // An unparseable conditional date is not a condition (RFC 9110 13.1.3), so the request proceeds.
        return Optional.empty();
    }

    private static Response cannotVerifyCopySource(int status, String message) {
        return new AzureErrorResponse("CannotVerifyCopySource", message).toXmlResponse(status);
    }

    private static Response invalidHeaderValue() {
        return new AzureErrorResponse("InvalidHeaderValue",
                "The value for one of the HTTP headers is not in the correct format.")
                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /**
     * The access check Azurite makes on a copy source that carries a SAS: the source is read as an anonymous request
     * with the source URL's query, in the source's account, and a failed check is answered
     * {@code CannotVerifyCopySource} with the status that read got. That read never passes the SAS verifier, so a
     * SAS outside its start and expiry times is refused here, as that verifier refuses it on a direct read. A source
     * without a SAS needs no check by default; with {@code strict-storage-access} see
     * {@link #authorizeCopySourceWithoutSas}.
     *
     * A From URL source whose SAS passes can still be refused for its {@code x-ms-copy-source-authorization}
     * ({@link #sasCopySourceAuthorizationRefusal}). A From URL source whose SAS fails is answered with the source
     * read's own status, error code and message ({@link #sasCopySourceRefused}).
     *
     * @param fromUrl whether the operation is one of the From URL family, which reads a private source only with
     *                the source's own credential in {@code x-ms-copy-source-authorization}; asynchronous Copy Blob
     *                takes no such header and reads a same-account source with the destination's credential
     * @param checksSourceProtocol whether the operation refuses a source SAS whose {@code spr} does not admit the
     *                             scheme the source is read over: Put Block From URL and asynchronous Copy Blob
     *                             ({@link #copySourceProtocolRefused})
     */
    private Response authorizeCopySource(AzureRequest request, CopySource source, boolean fromUrl,
                                         boolean checksSourceProtocol) {
        Map<String, String> query = source.singleQuery();
        Optional<StorageSasToken> token = StorageSasToken.from(query);
        if (token.isEmpty()) {
            return authorizeCopySourceWithoutSas(request, source, fromUrl);
        }
        if (!token.get().isValidAt(Instant.now())) {
            return sasCopySourceRefused(request, fromUrl, Response.Status.FORBIDDEN.getStatusCode(),
                    "AuthenticationFailed", COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        }
        if (copySourceProtocolUnpermitted(token.get())) {
            return sasCopySourceRefused(request, fromUrl, Response.Status.FORBIDDEN.getStatusCode(),
                    "AuthenticationFailed", COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        }
        if (copySourceProtocolRefused(request, source, token.get(), checksSourceProtocol)) {
            StorageAccessRefusal refusal = StorageAccessRefusal.mismatch("AuthorizationProtocolMismatch", "protocol");
            return sasCopySourceRefused(request, fromUrl, refusal.status(), refusal.code(), refusal.message());
        }
        String path = source.container() + "/" + source.blob();
        AzureRequest sourceRead = new AzureRequest("GET", source.account(), request.serviceType(), path,
                new SyntheticHttpHeaders(Map.of()), InputStream.nullInputStream(), query, source.query(), null,
                request.secure(), request.host(), request.remoteAddress(), path, null, request.authority())
                .withScope(request.scope());
        Optional<Response> denied =
                sasAuthorization.authorizeRead(sourceRead, source.container(), source.blob(), token.get());
        if (denied.isPresent()) {
            return sasCopySourceRefused(request, fromUrl, denied.get().getStatus(),
                    denied.get().getHeaderString("x-ms-error-code"), sourceErrorMessage(denied.get()));
        }
        return sasCopySourceAuthorizationRefusal(request, fromUrl);
    }

    /**
     * A copy source whose SAS the source refused. A live probe on 2026-12-14 (Put Blob From URL, Put Block From URL
     * and Copy Blob From URL, a block blob source with a blob service SAS) answered each refusal with
     * {@code 403 CannotVerifyCopySource} carrying the message the source read got, at every version, and from
     * 2024-02-04 on the source's status and error code as {@link #copySourceRefused} writes them: an expired or
     * not-yet-valid SAS and a bad signature {@code AuthenticationFailed} with the Shared Key signature message, a SAS
     * without {@code r} {@code AuthorizationPermissionMismatch} with "This request is not authorized to perform this
     * operation using this permission.", and an HTTPS-only SAS on an {@code http} source (Put Block From URL only)
     * {@code AuthorizationProtocolMismatch}. Those are the codes and messages a direct read with the same SAS gets.
     * Asynchronous Copy Blob was not probed and keeps the Shared Key signature message with no source details.
     */
    private static Response sasCopySourceRefused(AzureRequest request, boolean fromUrl, int status,
                                                 String sourceErrorCode, String message) {
        if (!fromUrl) {
            return cannotVerifyCopySourceSas(status);
        }
        return copySourceRefused(request, status, sourceErrorCode, message);
    }

    /**
     * The first line of a refused source read's {@code Message}: the source's own message without the
     * {@code RequestId} and {@code Time} lines Azure appends, as {@code CopySourceErrorMessage} carries it.
     */
    private static String sourceErrorMessage(Response denied) {
        if (!(denied.getEntity() instanceof String xml)) {
            return COPY_SOURCE_UNVERIFIABLE_MESSAGE;
        }
        String message = XmlParser.extractFirst(xml, "Message", COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        int lineEnd = message.indexOf('\n');
        if (lineEnd < 0) {
            return message;
        }
        return message.substring(0, lineEnd);
    }

    /**
     * With {@code strict-storage-access}, a From URL source whose SAS passed its checks but which also carries an
     * {@code x-ms-copy-source-authorization}. Azure looks at the header even though the SAS alone would do, and
     * refuses every non-blank value, a valid Bearer token included (live probe 2026-12-13, Put Blob From URL, with
     * Put Block From URL and Copy Blob From URL sent {@code Basic}):
     * <ul>
     *   <li>{@code Bearer} with a token, well-formed or not: {@code 400}, source error code
     *   {@code InvalidAuthenticationInfo}</li>
     *   <li>{@code Bearer} with no token, and {@code SharedKey}: {@code 400} with no source error code</li>
     *   <li>any other scheme ({@code Basic}, {@code Negotiate}, {@code Digest}): {@code 403} with no source error
     *   code</li>
     * </ul>
     * An empty or blank header counts as absent and the SAS copies. The messages were not captured; these are the
     * ones the same answers carry without a SAS. The check runs after the SAS's own checks, so a SAS that fails them
     * gets that refusal ({@link #sasCopySourceRefused}, live probe 2026-12-14 without the header) whatever the header
     * holds; a failing SAS together with the header was not probed.
     */
    private Response sasCopySourceAuthorizationRefusal(AzureRequest request, boolean fromUrl) {
        if (!fromUrl) {
            return null;
        }
        if (!config.strictStorageAccess()) {
            return null;
        }
        String authorization = request.headers().getHeaderString(COPY_SOURCE_AUTHORIZATION_HEADER);
        if (authorization == null) {
            return null;
        }
        if (authorization.isBlank()) {
            return null;
        }
        if (isSharedKeyScheme(authorization)) {
            return copySourceRefused(request, Response.Status.BAD_REQUEST.getStatusCode(), null,
                    COPY_SOURCE_MALFORMED_MESSAGE);
        }
        if (hasNonBearerScheme(authorization)) {
            return copySourceRefused(request, Response.Status.FORBIDDEN.getStatusCode(), null,
                    COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        }
        if (isBearerWithoutToken(authorization)) {
            return copySourceRefused(request, Response.Status.BAD_REQUEST.getStatusCode(), null,
                    COPY_SOURCE_MALFORMED_MESSAGE);
        }
        return copySourceRefused(request, Response.Status.BAD_REQUEST.getStatusCode(), "InvalidAuthenticationInfo",
                COPY_SOURCE_MALFORMED_MESSAGE);
    }

    /**
     * With {@code strict-storage-access}, whether the source's SAS carries an {@code spr} Learn does not permit, such
     * as {@code http}. A direct read with such a SAS is {@code 403 AuthenticationFailed} (live probe of the Queue
     * service, 2026-12-13), and every copy source refusal the 2026-12-14 probe covered mirrored the direct read, so
     * every copy operation refuses it that way; the copy case itself was not probed.
     */
    private boolean copySourceProtocolUnpermitted(StorageSasToken token) {
        if (!config.strictStorageAccess()) {
            return false;
        }
        return !token.hasPermittedProtocol();
    }

    /**
     * With {@code strict-storage-access}, whether the source's SAS was signed for a protocol ({@code spr}) the source
     * is not read over. A live probe on 2026-12-14 with an HTTPS-only SAS on an {@code http://} source refused only
     * Put Block From URL ({@code 403}, source error code {@code AuthorizationProtocolMismatch}); Put Blob From URL and
     * Copy Blob From URL copied, at 2023-11-03 and 2025-11-05 alike. Asynchronous Copy Blob was not probed and keeps
     * the check.
     */
    private boolean copySourceProtocolRefused(AzureRequest request, CopySource source, StorageSasToken token,
                                              boolean checksSourceProtocol) {
        if (!checksSourceProtocol) {
            return false;
        }
        if (!config.strictStorageAccess()) {
            return false;
        }
        return !token.allowsScheme(copySourceScheme(request, source));
    }

    /**
     * The scheme the service reads a copy source over, which its SAS's {@code spr} must admit: the source URL's own,
     * or, for a source given as a path, the scheme of the request that names it.
     */
    private static String copySourceScheme(AzureRequest request, CopySource source) {
        if (source.scheme() != null) {
            return source.scheme();
        }
        return RequestUrls.resolveScheme(request);
    }

    /**
     * With {@code strict-storage-access}, a copy source that carries no SAS is read as Azure reads it. A source
     * container with a public access level is read anonymously by every copy. Otherwise a From URL operation reads
     * the source only with a Bearer token for the source account in {@code x-ms-copy-source-authorization}
     * ({@link #authorizeFromUrlCopySourceWithoutSas}), and asynchronous Copy Blob with the destination request's own
     * identity when that is the account key (Shared Key) or a Bearer token and the source is in the same account.
     */
    private Response authorizeCopySourceWithoutSas(AzureRequest request, CopySource source, boolean fromUrl) {
        if (!config.strictStorageAccess()) {
            return null;
        }
        if (publicAccessLevel(source.account(), source.container()).isPresent()) {
            return null;
        }
        if (fromUrl) {
            return authorizeFromUrlCopySourceWithoutSas(request, source);
        }
        AuthContext auth = request.authContext();
        boolean sameAccount = source.account().equals(request.accountName());
        if (sameAccount && auth != null && auth.type() == AuthType.SHARED_KEY && auth.signingKey().isPresent()) {
            return null;
        }
        if (sameAccount && auth != null && auth.type() == AuthType.BEARER) {
            return null;
        }
        return cannotVerifyCopySourceSas(Response.Status.FORBIDDEN.getStatusCode());
    }

    /**
     * A From URL operation's private source without a SAS. Learn's Put Blob From URL, Put Block From URL and Copy
     * Blob From URL pages require a public source, a SAS, or a Bearer token in
     * {@code x-ms-copy-source-authorization}: the destination's own Shared Key or Bearer token never reaches the
     * source. With no such header the service reads the source anonymously, and the SDKs' live-recorded tests
     * expect that read's {@code 401 NoAuthenticationInformation} back in the copy-source headers. A live probe on
     * 2026-12-13 got that 401 also on a source account whose {@code allowBlobPublicAccess} is false, for a private
     * container and for one that kept a stored public access level, and the same 401 and body for an empty or blank
     * header, which counts as absent. A token that is
     * sent but refused gets {@code 401 InvalidAuthenticationInfo} (Java SDK recording
     * {@code OAuthCopySourceTests.blockBlobUploadFromURLSourceOauthFail}), and a header that is not
     * {@code Bearer <token>} gets {@code 400 InvalidAuthenticationInfo} (.NET SDK recording
     * {@code SyncCopyFromUri_SourceBearerTokenFail}). A live probe on 2026-12-13 answered {@code Bearer} with no
     * token with the same 400 and message but no source error code, in neither the header nor the body. The same
     * probe answered another scheme with {@code 403} and the Shared Key signature message, identically for all three
     * operations: {@code SharedKey} with the source error code {@code AuthenticationFailed}, and {@code Basic},
     * {@code Negotiate} and {@code Digest} with no source error code. Schemes outside those probed get the
     * {@code Basic} answer here.
     */
    private Response authorizeFromUrlCopySourceWithoutSas(AzureRequest request, CopySource source) {
        String authorization = request.headers().getHeaderString(COPY_SOURCE_AUTHORIZATION_HEADER);
        if (authorization == null) {
            return copySourceUnauthenticated(request);
        }
        if (authorization.isBlank()) {
            return copySourceUnauthenticated(request);
        }
        if (isSharedKeyScheme(authorization)) {
            return copySourceRefused(request, Response.Status.FORBIDDEN.getStatusCode(), "AuthenticationFailed",
                    COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        }
        if (hasNonBearerScheme(authorization)) {
            return copySourceRefused(request, Response.Status.FORBIDDEN.getStatusCode(), null,
                    COPY_SOURCE_UNVERIFIABLE_MESSAGE);
        }
        if (isBearerWithoutToken(authorization)) {
            return copySourceRefused(request, Response.Status.BAD_REQUEST.getStatusCode(), null,
                    COPY_SOURCE_MALFORMED_MESSAGE);
        }
        if (!isWellFormedBearer(authorization)) {
            return copySourceRefused(request, Response.Status.BAD_REQUEST.getStatusCode(),
                    "InvalidAuthenticationInfo", COPY_SOURCE_MALFORMED_MESSAGE);
        }
        if (accessGate.acceptsCopySourceBearer(request, source.account())) {
            return null;
        }
        return copySourceRefused(request, Response.Status.UNAUTHORIZED.getStatusCode(), "InvalidAuthenticationInfo",
                COPY_SOURCE_UNAUTHENTICATED_MESSAGE);
    }

    /**
     * Whether an {@code x-ms-copy-source-authorization} value is the scheme {@code Bearer} followed by exactly one
     * token. A missing token or extra whitespace-separated parts is the malformed header Azure answers with 400.
     */
    private static boolean isWellFormedBearer(String authorization) {
        String[] parts = authorization.trim().split("\\s+");
        if (parts.length != 2) {
            return false;
        }
        return "Bearer".equalsIgnoreCase(parts[0]);
    }

    /**
     * The value names a scheme, its first whitespace-separated word, other than {@code Bearer} (case-insensitive). A
     * blank value names no scheme; the caller has already taken it as absent.
     */
    private static boolean hasNonBearerScheme(String authorization) {
        String trimmed = authorization.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String scheme = trimmed.split("\\s+", 2)[0];
        return !"Bearer".equalsIgnoreCase(scheme);
    }

    /** A From URL source read with no credential: {@code 401 NoAuthenticationInformation}. */
    private static Response copySourceUnauthenticated(AzureRequest request) {
        return copySourceRefused(request, Response.Status.UNAUTHORIZED.getStatusCode(), "NoAuthenticationInformation",
                COPY_SOURCE_UNAUTHENTICATED_MESSAGE);
    }

    /** The value's scheme, its first whitespace-separated word, is {@code SharedKey} (case-insensitive). */
    private static boolean isSharedKeyScheme(String authorization) {
        String scheme = authorization.trim().split("\\s+", 2)[0];
        return "SharedKey".equalsIgnoreCase(scheme);
    }

    /** The value is the scheme {@code Bearer} alone, with no token after it. */
    private static boolean isBearerWithoutToken(String authorization) {
        return "Bearer".equalsIgnoreCase(authorization.trim());
    }

    /**
     * The answer to a From URL copy whose source refused the read: {@code CannotVerifyCopySource} with the source
     * read's status, with that status and the source's error code in {@code x-ms-copy-source-status-code} and
     * {@code x-ms-copy-source-error-code} and, as the service writes them, in the error body. A null
     * {@code sourceErrorCode} leaves out both the header and the {@code CopySourceErrorCode} element, as Azure does
     * when the source read failed before it produced an error code.
     *
     * <p>Learn's Copy API error response section dates the copy-source headers and elements from version 2024-02-04.
     * A live probe against Azure on 2026-12-13 agreed: at {@code x-ms-version} 2023-11-03, 2021-08-06 and 2020-10-02
     * the same refusal had the same status but neither the headers nor the elements, only {@code Code} and
     * {@code Message}, and at 2024-08-04 and 2025-11-05 both. A request without {@code x-ms-version} is read as the
     * current version ({@link StorageServiceVersion#of}), as Shared Key reads it, and gets them.</p>
     */
    private static Response copySourceRefused(AzureRequest request, int status, String sourceErrorCode,
                                              String message) {
        if (!StorageServiceVersion.atLeast(request, COPY_SOURCE_DETAILS_VERSION)) {
            return cannotVerifyCopySource(status, message);
        }
        String xml = new XmlBuilder()
                .start("Error")
                .elem("Code", "CannotVerifyCopySource")
                .elem("Message", message)
                .elem("CopySourceStatusCode", status)
                .elem("CopySourceErrorCode", sourceErrorCode)
                .elem("CopySourceErrorMessage", message)
                .end("Error")
                .build();
        Response.ResponseBuilder response = Response.status(status)
                .type(MediaType.APPLICATION_XML)
                .header("x-ms-error-code", "CannotVerifyCopySource")
                .header("x-ms-copy-source-status-code", status)
                .entity(xml);
        if (sourceErrorCode != null) {
            response.header("x-ms-copy-source-error-code", sourceErrorCode);
        }
        return response.build();
    }

    private static Response cannotVerifyCopySourceSas(int status) {
        return cannotVerifyCopySource(status, COPY_SOURCE_UNVERIFIABLE_MESSAGE);
    }

    // ── ADLS Gen2 filesystem/path compatibility for Hadoop ABFS 3.3.4 ───────

    private Response createDataLakeFilesystem(AzureRequest request, String filesystem) {
        Response authFailure = authorizeCreate(request, filesystem, null);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            String key = nsKey(request.accountName(), filesystem);
            if (store.get(key).isPresent()) {
                return new AzureErrorResponse("FilesystemAlreadyExists",
                        "The specified filesystem already exists.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            Instant now = Instant.now();
            Map<String, String> metadata = defaultDataLakeMetadata("", true, null);
            metadata.put(DATALAKE_FILESYSTEM_PROPERTIES_KEY,
                    headerOrEmpty(request, "x-ms-properties"));
            metadata.put(CREATION_TIME_KEY, now.toString());
            String etag = etags.next();
            store.put(key, new StoredObject("", new byte[0], metadata, now, etag));
            return Response.status(Response.Status.CREATED)
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response getDataLakeRootPathStatus(AzureRequest request, String filesystem) {
        Response authFailure = authorizeRead(request, filesystem, null);
        if (authFailure != null) {
            return authFailure;
        }
        Optional<StoredObject> sentinel = readContainer(nsKey(request.accountName(), filesystem));
        if (sentinel.isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        StoredObject object = sentinel.get();
        Map<String, String> metadata = object.metadata();
        Response.ResponseBuilder builder = Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(effectiveLastModified(object)))
                .header("ETag", effectiveEtag(object, nsKey(request.accountName(), filesystem)))
                .header(HttpHeaders.CONTENT_LENGTH, 0)
                .header("x-ms-resource-type", "directory")
                .header("x-ms-owner", metadata.getOrDefault(DATALAKE_OWNER_KEY, DATALAKE_OWNER))
                .header("x-ms-group", metadata.getOrDefault(DATALAKE_GROUP_KEY, DATALAKE_GROUP))
                .header("x-ms-permissions", metadata.getOrDefault(
                        DATALAKE_PERMISSIONS_KEY, DATALAKE_DIRECTORY_PERMISSIONS))
                .header("x-ms-request-server-encrypted", "true");
        if (request.queryParams().get("action") == null) {
            builder.header("x-ms-properties", metadata.getOrDefault(DATALAKE_PROPERTIES_KEY, ""));
        }
        return builder.build();
    }

    private Response getDataLakeFilesystemProperties(AzureRequest request, String filesystem) {
        Response authFailure = authorizeRead(request, filesystem, null);
        if (authFailure != null) {
            return authFailure;
        }
        Optional<StoredObject> sentinel = readContainer(nsKey(request.accountName(), filesystem));
        if (sentinel.isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        StoredObject so = sentinel.get();
        Instant modified = effectiveLastModified(so);
        return Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(modified))
                .header("ETag", effectiveEtag(so, nsKey(request.accountName(), filesystem)))
                .header("x-ms-properties", so.metadata().getOrDefault(DATALAKE_FILESYSTEM_PROPERTIES_KEY, ""))
                .build();
    }

    private Response setDataLakeFilesystemProperties(AzureRequest request, String filesystem) {
        Response authFailure = authorizeWrite(request, filesystem, null);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            String key = nsKey(request.accountName(), filesystem);
            Optional<StoredObject> sentinel = store.get(key);
            if (sentinel.isEmpty()) {
                return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            StoredObject current = sentinel.get();
            Map<String, String> metadata = new HashMap<>(current.metadata());
            metadata.put(DATALAKE_FILESYSTEM_PROPERTIES_KEY, headerOrEmpty(request, "x-ms-properties"));
            ensureDataLakeDefaults(metadata, true);
            Instant now = Instant.now();
            String etag = etags.next();
            store.put(key, new StoredObject(current.key(), current.data(), metadata, now, etag));
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response deleteDataLakeFilesystem(AzureRequest request, String filesystem) {
        Response authFailure = authorizeDelete(request, filesystem, null);
        if (authFailure != null) {
            return authFailure;
        }
        return leaseService.exclusively(() -> {
            String nsKey = nsKey(request.accountName(), filesystem);
            if (store.get(nsKey).isEmpty()) {
                return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            // Filesystem Delete has no lease header, so an active container lease always refuses it.
            if (leaseService.hasActiveContainerLease(BlobLeaseService.containerKey(request.accountName(), filesystem))) {
                return new AzureErrorResponse("LeaseIdMissing", BlobLeaseService.CONTAINER_LEASE_ID_MISSING)
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
            removeContainer(request.accountName(), filesystem);
            return Response.status(Response.Status.ACCEPTED).build();
        });
    }

    /** Hadoop createPath(), including its default conditional-overwrite flow. */
    private Response createDataLakePath(AzureRequest request, String filesystem, String path) {
        String contentLengthHeader = request.headers().getHeaderString(HttpHeaders.CONTENT_LENGTH);
        if (contentLengthHeader != null) {
            try {
                if (Long.parseLong(contentLengthHeader) != 0L) {
                    return new AzureErrorResponse("ContentLengthMustBeZero",
                            "The Content-Length request header must be zero.")
                            .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
                }
            } catch (NumberFormatException e) {
                return new AzureErrorResponse("InvalidHeaderValue",
                        "The value for one of the HTTP headers is not in the correct format.")
                        .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
        }

        boolean directory = "directory".equals(request.queryParams().get("resource"));
        String key = objKey(request.accountName(), filesystem, path);
        return write(request, () -> {
            if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
                return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            DataLakePathState state = resolveDataLakePath(request.accountName(), filesystem, path);
            boolean exists = state != null;
            Response authFailure = exists
                    ? authorizeWrite(request, filesystem, path)
                    : authorizeCreate(request, filesystem, path);
            if (authFailure != null) {
                return authFailure;
            }

            String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
            if (exists && ifNoneMatch != null && "*".equals(ifNoneMatch.trim())) {
                Response error = new AzureErrorResponse("PathAlreadyExists",
                        "The specified path already exists.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
                return Response.fromResponse(error)
                        .header("x-ms-existing-resource-type", state.directory() ? "directory" : "file")
                        .build();
            }

            String ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH);
            if (ifMatch != null && (state == null || !etagMatches(ifMatch, state.object().etag()))) {
                return new AzureErrorResponse("ConditionNotMet",
                        "The condition specified using HTTP conditional header(s) is not met.")
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }

            if (state != null && state.directory() != directory) {
                return new AzureErrorResponse("PathConflict",
                        "The path conflicts with an existing resource of a different type.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }

            Response leaseFailure = state != null && !state.implicit()
                    ? leaseService.validateDataLakeWrite(request, key)
                    : null;
            if (leaseFailure != null) {
                return leaseFailure;
            }

            Optional<StoredObject> existing = store.get(key);
            String blobType = "AppendBlob".equalsIgnoreCase(request.queryParams().get("blobType"))
                    ? "AppendBlob" : "BlockBlob";
            if (!versions.accepts(request.accountName(), key, existing, blobType)) {
                return invalidBlobType().toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            Map<String, String> metadata = defaultDataLakeMetadata(path, directory, request);
            metadata.put(CREATION_TIME_KEY, createdOn(existing).toString());
            if (existing.isPresent()) {
                // Conditional overwrite replaces file content but keeps path identity and user
                // properties. Hadoop supplies x-ms-permissions/x-ms-umask on create; when it does
                // not, preserve the existing POSIX mode/ACL rather than resetting them to defaults.
                Map<String, String> currentMetadata = existing.get().metadata();
                if (!directory && "BlockBlob".equals(blobType)
                        && "BlockBlob".equalsIgnoreCase(currentMetadata.getOrDefault("BlobType", "BlockBlob"))) {
                    copyIfPresent(currentMetadata, metadata, ACCESS_TIER_KEY);
                    copyIfPresent(currentMetadata, metadata, ACCESS_TIER_CHANGE_TIME_KEY);
                }
                copyIfPresent(currentMetadata, metadata, DATALAKE_PROPERTIES_KEY);
                copyIfPresent(currentMetadata, metadata, DATALAKE_OWNER_KEY);
                copyIfPresent(currentMetadata, metadata, DATALAKE_GROUP_KEY);
                String requestedPermissions = request.headers().getHeaderString("x-ms-permissions");
                if (requestedPermissions == null || requestedPermissions.isBlank()) {
                    copyIfPresent(currentMetadata, metadata, DATALAKE_PERMISSIONS_KEY);
                    copyIfPresent(currentMetadata, metadata, DATALAKE_ACL_KEY);
                } else {
                    metadata.put(DATALAKE_ACL_KEY, applyPermissionsToAcl(
                            currentMetadata.get(DATALAKE_ACL_KEY), metadata.get(DATALAKE_PERMISSIONS_KEY)));
                }
            }

            metadata.put("BlobType", blobType);
            String customerProvidedKeySha256 =
                    request.headers().getHeaderString("x-ms-encryption-key-sha256");
            if (customerProvidedKeySha256 != null) {
                metadata.put(CUSTOMER_PROVIDED_KEY_SHA256, customerProvidedKeySha256);
            }
            if (isHierarchicalNamespaceEnabled(request.accountName())) {
                createMissingDataLakeParents(request.accountName(), filesystem, path);
            }
            String etag = etags.next();
            Instant now = Instant.now();
            store.put(key, new StoredObject(path, new byte[0], metadata, now, etag));
            if (!directory) {
                clearDataLakeAppendChunks(request.accountName(), filesystem, path);
            }
            return Response.status(Response.Status.CREATED)
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .header("x-ms-request-server-encrypted", "true")
                    .header(HttpHeaders.CONTENT_LENGTH, 0)
                    .build();
        });
    }

    /**
     * Stores each missing parent of {@code path} as a real directory, as a hierarchical namespace
     * holds them. This is inferred, not checked against a real account: Hadoop ABFS's
     * {@code create()} must create missing parents and sends only Create Path, so it relies on the
     * service doing so. Existing parents are left as they are.
     */
    private void createMissingDataLakeParents(String account, String filesystem, String path) {
        for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
            String parent = path.substring(0, slash);
            String parentKey = objKey(account, filesystem, parent);
            if (store.get(parentKey).isEmpty()) {
                Instant now = Instant.now();
                Map<String, String> metadata = defaultDataLakeMetadata(parent, true, null);
                metadata.put(CREATION_TIME_KEY, now.toString());
                metadata.put("BlobType", "BlockBlob");
                store.put(parentKey, new StoredObject(parent, new byte[0], metadata, now, etags.next()));
            }
        }
    }

    private Response setDataLakePathProperties(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeWrite(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            DataLakePathState state = resolveDataLakePath(request.accountName(), filesystem, path);
            if (state == null) {
                return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            boolean root = path == null || path.isBlank() || "/".equals(path);
            // Validate against the visible ETag first. Implicit directories expose a
            // deterministic synthetic ETag; materializing a marker before this check
            // would replace it and make Hadoop getAclStatus -> setAcl If-Match fail.
            Response conditionFailure = validateDataLakeConditions(request, Optional.of(state.object()));
            if (conditionFailure != null) {
                return conditionFailure;
            }
            StoredObject current = root
                    ? state.object()
                    : materializeIfImplicitDirectory(request.accountName(), filesystem, path, state);
            if (!root) {
                Response leaseFailure = leaseService.validateDataLakeWrite(request,
                        objKey(request.accountName(), filesystem, path));
                if (leaseFailure != null) {
                    return leaseFailure;
                }
            }
            Map<String, String> metadata = new HashMap<>(current.metadata());
            metadata.put(DATALAKE_PROPERTIES_KEY, headerOrEmpty(request, "x-ms-properties"));
            ensureDataLakeDefaults(metadata, state.directory());
            String etag = etags.next();
            Instant now = Instant.now();
            String storageKey = root ? nsKey(request.accountName(), filesystem)
                    : objKey(request.accountName(), filesystem, path);
            String objectName = root ? current.key() : path;
            store.put(storageKey,
                    new StoredObject(objectName, current.data(), metadata, now, etag));
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response getDataLakeAccessControl(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeRead(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (!isHierarchicalNamespaceEnabled(request.accountName())) {
            return new AzureErrorResponse("HierarchicalNamespaceNotEnabled",
                    "This operation is only supported on a hierarchical namespace account.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        DataLakePathState state = resolveDataLakePath(request.accountName(), filesystem, path);
        if (state == null) {
            return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        StoredObject object = state.object();
        Map<String, String> metadata = object.metadata();
        String permissions = metadata.getOrDefault(DATALAKE_PERMISSIONS_KEY,
                state.directory() ? DATALAKE_DIRECTORY_PERMISSIONS : DATALAKE_FILE_PERMISSIONS);
        String acl = metadata.getOrDefault(DATALAKE_ACL_KEY,
                state.directory() ? DATALAKE_DEFAULT_DIRECTORY_ACL : DATALAKE_DEFAULT_FILE_ACL);
        return Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(effectiveLastModified(object)))
                .header("ETag", effectiveEtag(object, state.key()))
                .header("x-ms-owner", metadata.getOrDefault(DATALAKE_OWNER_KEY, DATALAKE_OWNER))
                .header("x-ms-group", metadata.getOrDefault(DATALAKE_GROUP_KEY, DATALAKE_GROUP))
                .header("x-ms-permissions", permissions)
                .header("x-ms-acl", acl)
                .build();
    }

    private Response setDataLakeAccessControl(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeWrite(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (!isHierarchicalNamespaceEnabled(request.accountName())) {
            return new AzureErrorResponse("HierarchicalNamespaceNotEnabled",
                    "This operation is only supported on a hierarchical namespace account.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        return write(request, () -> {
            if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
                return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            DataLakePathState state = resolveDataLakePath(request.accountName(), filesystem, path);
            if (state == null) {
                return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            boolean root = path == null || path.isBlank() || "/".equals(path);
            // Validate against the visible ETag first. Implicit directories expose a
            // deterministic synthetic ETag; materializing a marker before this check
            // would replace it and make Hadoop getAclStatus -> setAcl If-Match fail.
            Response conditionFailure = validateDataLakeConditions(request, Optional.of(state.object()));
            if (conditionFailure != null) {
                return conditionFailure;
            }
            StoredObject current = root
                    ? state.object()
                    : materializeIfImplicitDirectory(request.accountName(), filesystem, path, state);
            if (!root) {
                Response leaseFailure = leaseService.validateDataLakeWrite(request,
                        objKey(request.accountName(), filesystem, path));
                if (leaseFailure != null) {
                    return leaseFailure;
                }
            }

            Map<String, String> metadata = new HashMap<>(current.metadata());
            ensureDataLakeDefaults(metadata, state.directory());
            putIfHeaderPresent(request, metadata, "x-ms-owner", DATALAKE_OWNER_KEY);
            putIfHeaderPresent(request, metadata, "x-ms-group", DATALAKE_GROUP_KEY);

            String permissionHeader = request.headers().getHeaderString("x-ms-permissions");
            if (permissionHeader != null && !permissionHeader.isBlank()) {
                String permissions = normalizeDataLakePermissions(permissionHeader, null, state.directory());
                String updatedAcl = applyPermissionsToAcl(metadata.get(DATALAKE_ACL_KEY), permissions);
                metadata.put(DATALAKE_ACL_KEY, updatedAcl);
                // Hadoop derives FileStatus.hasAcl from the trailing '+' in x-ms-permissions.
                // chmod/setPermission must not make an existing extended ACL disappear; the
                // group mode bits update mask:: while named ACL entries stay intact.
                metadata.put(DATALAKE_PERMISSIONS_KEY,
                        isExtendedAcl(updatedAcl) && !permissions.endsWith("+")
                                ? permissions + "+" : permissions);
            }

            String aclHeader = request.headers().getHeaderString("x-ms-acl");
            if (aclHeader != null) {
                metadata.put(DATALAKE_ACL_KEY, aclHeader);
                if (permissionHeader == null || permissionHeader.isBlank()) {
                    String derived = permissionsFromAcl(aclHeader, state.directory());
                    if (isExtendedAcl(aclHeader) && !derived.endsWith("+")) {
                        derived += "+";
                    }
                    metadata.put(DATALAKE_PERMISSIONS_KEY, derived);
                }
            }

            Instant now = Instant.now();
            String etag = etags.next();
            String storageKey = root ? nsKey(request.accountName(), filesystem)
                    : objKey(request.accountName(), filesystem, path);
            store.put(storageKey, new StoredObject(current.key(), current.data(), metadata, now, etag));
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response checkDataLakeAccess(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeRead(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (!isHierarchicalNamespaceEnabled(request.accountName())) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        String fsAction = request.queryParams().get("fsAction");
        if (fsAction == null || fsAction.isBlank() || !fsAction.matches("[rwx-]{1,3}")) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (resolveDataLakePath(request.accountName(), filesystem, path) == null) {
            return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        // Authentication/authorization is already handled by the emulator. Hadoop only needs
        // the HNS access-check wire contract here; a full POSIX authorization engine is outside
        // the storage emulator scope.
        return Response.ok().build();
    }

    private Response leaseDataLakePath(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeLease(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            DataLakePathState state = resolveDataLakePath(request.accountName(), filesystem, path);
            if (state == null) {
                return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            StoredObject object = materializeIfImplicitDirectory(request.accountName(), filesystem, path, state);
            return leaseService.handleDataLakeLeaseOp(request,
                    objKey(request.accountName(), filesystem, path),
                    isHierarchicalNamespaceEnabled(request.accountName()),
                    object.etag(), RFC1123_DATE_TIME.format(object.lastModified()));
        });
    }

    private DataLakePathState resolveDataLakePath(String account, String filesystem, String path) {
        if (path == null || path.isBlank() || "/".equals(path)) {
            String key = nsKey(account, filesystem);
            return readContainer(key).map(object -> new DataLakePathState(key, object, true, false, true)).orElse(null);
        }
        String normalized = normalizeDataLakePath(path);
        if (normalized == null) {
            return null;
        }
        String key = objKey(account, filesystem, normalized);
        Optional<StoredObject> exact = store.get(key);
        if (exact.isPresent()) {
            boolean directory = "directory".equals(exact.get().metadata().get(DATALAKE_RESOURCE_TYPE_KEY));
            return new DataLakePathState(key, exact.get(), directory, false, false);
        }
        String prefix = key + "/";
        List<StoredObject> descendants = store.scan(candidate -> candidate.startsWith(prefix)).stream()
                .filter(object -> !isDataLakeInternalStoredObject(object))
                .toList();
        if (descendants.isEmpty()) {
            return null;
        }
        StoredObject latest = descendants.stream()
                .max(Comparator.comparing(StoredObject::lastModified))
                .orElse(NS_SENTINEL);
        Map<String, String> metadata = defaultDataLakeMetadata(normalized, true, null);
        String etag = "implicit-" + Integer.toHexString(key.hashCode());
        StoredObject synthetic = new StoredObject(normalized, new byte[0], metadata,
                effectiveLastModified(latest), etag);
        return new DataLakePathState(key, synthetic, true, true, false);
    }

    private StoredObject materializeIfImplicitDirectory(
            String account, String filesystem, String path, DataLakePathState state) {
        if (!state.implicit()) {
            return state.object();
        }
        String normalized = normalizeDataLakePath(path);
        Map<String, String> metadata = new HashMap<>(state.object().metadata());
        metadata.put("Name", normalized);
        metadata.put(DATALAKE_RESOURCE_TYPE_KEY, "directory");
        metadata.put(CREATION_TIME_KEY, state.object().lastModified().toString());
        ensureDataLakeDefaults(metadata, true);
        String etag = etags.next();
        StoredObject marker = new StoredObject(normalized, new byte[0], metadata,
                Instant.now(), etag);
        store.put(objKey(account, filesystem, normalized), marker);
        return marker;
    }

    private static Map<String, String> defaultDataLakeMetadata(
            String path, boolean directory, AzureRequest request) {
        Map<String, String> metadata = new HashMap<>();
        metadata.put("Name", path == null ? "" : path);
        metadata.put(DATALAKE_RESOURCE_TYPE_KEY, directory ? "directory" : "file");
        if (directory) {
            metadata.put(USER_METADATA_PREFIX + "hdi_isfolder", "true");
        }
        metadata.put(DATALAKE_OWNER_KEY, DATALAKE_OWNER);
        metadata.put(DATALAKE_GROUP_KEY, DATALAKE_GROUP);
        String requestedPermissions = request == null ? null
                : request.headers().getHeaderString("x-ms-permissions");
        String umask = request == null ? null : request.headers().getHeaderString("x-ms-umask");
        String permissions = normalizeDataLakePermissions(requestedPermissions, umask, directory);
        metadata.put(DATALAKE_PERMISSIONS_KEY, permissions);
        metadata.put(DATALAKE_ACL_KEY, aclFromPermissions(permissions));
        return metadata;
    }

    private static void ensureDataLakeDefaults(Map<String, String> metadata, boolean directory) {
        metadata.putIfAbsent(DATALAKE_RESOURCE_TYPE_KEY, directory ? "directory" : "file");
        if (directory) {
            metadata.putIfAbsent(USER_METADATA_PREFIX + "hdi_isfolder", "true");
        }
        metadata.putIfAbsent(DATALAKE_OWNER_KEY, DATALAKE_OWNER);
        metadata.putIfAbsent(DATALAKE_GROUP_KEY, DATALAKE_GROUP);
        String permissions = metadata.getOrDefault(DATALAKE_PERMISSIONS_KEY,
                directory ? DATALAKE_DIRECTORY_PERMISSIONS : DATALAKE_FILE_PERMISSIONS);
        metadata.put(DATALAKE_PERMISSIONS_KEY, permissions);
        metadata.putIfAbsent(DATALAKE_ACL_KEY, aclFromPermissions(permissions));
    }

    private static String normalizeDataLakePermissions(String permissions, String umask, boolean directory) {
        if (permissions == null || permissions.isBlank()) {
            return directory ? DATALAKE_DIRECTORY_PERMISSIONS : DATALAKE_FILE_PERMISSIONS;
        }
        String value = permissions.trim();
        if (value.matches("[0-7]{3,4}")) {
            int mode = Integer.parseInt(value, 8);
            if (umask != null && umask.trim().matches("[0-7]{3,4}")) {
                mode &= ~Integer.parseInt(umask.trim(), 8);
            }
            return symbolicPermissions(mode);
        }
        return value;
    }

    private static String symbolicPermissions(int mode) {
        StringBuilder result = new StringBuilder(9);
        int[] bits = {0400, 0200, 0100, 0040, 0020, 0010, 0004, 0002, 0001};
        char[] chars = {'r','w','x','r','w','x','r','w','x'};
        for (int i = 0; i < bits.length; i++) {
            result.append((mode & bits[i]) != 0 ? chars[i] : '-');
        }
        if ((mode & 01000) != 0) {
            result.setCharAt(8, result.charAt(8) == 'x' ? 't' : 'T');
        }
        return result.toString();
    }

    private static String aclFromPermissions(String permissionString) {
        String permissions = permissionString == null ? "---------" : permissionString.replace("+", "");
        if (permissions.length() < 9) {
            permissions = "---------";
        }
        return "user::" + permissions.substring(0, 3)
                + ",group::" + permissions.substring(3, 6)
                + ",other::" + permissions.substring(6, 9);
    }

    private static String permissionsFromAcl(String acl, boolean directory) {
        if (acl == null || acl.isBlank()) {
            return directory ? DATALAKE_DIRECTORY_PERMISSIONS : DATALAKE_FILE_PERMISSIONS;
        }
        String user = null, group = null, mask = null, other = null;
        for (String entry : acl.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.startsWith("user::")) user = trimmed.substring("user::".length());
            if (trimmed.startsWith("group::")) group = trimmed.substring("group::".length());
            if (trimmed.startsWith("mask::")) mask = trimmed.substring("mask::".length());
            if (trimmed.startsWith("other::")) other = trimmed.substring("other::".length());
        }
        if (user == null || group == null || other == null) {
            return directory ? DATALAKE_DIRECTORY_PERMISSIONS : DATALAKE_FILE_PERMISSIONS;
        }
        return user + (mask != null ? mask : group) + other;
    }

    /**
     * chmod/setPermission changes the POSIX mode without deleting named ACL
     * entries. For an extended ACL the mode's group bits represent the ACL
     * mask; for a basic ACL they represent group:: directly.
     */
    private static String applyPermissionsToAcl(String existingAcl, String permissionString) {
        String permissions = permissionString == null ? "---------" : permissionString.replace("+", "");
        if (permissions.length() < 9 || existingAcl == null || existingAcl.isBlank()) {
            return aclFromPermissions(permissionString);
        }
        boolean extended = isExtendedAcl(existingAcl);
        List<String> entries = new ArrayList<>();
        boolean userSeen = false, groupSeen = false, maskSeen = false, otherSeen = false;
        for (String entry : existingAcl.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.startsWith("user::")) {
                entries.add("user::" + permissions.substring(0, 3));
                userSeen = true;
            } else if (trimmed.startsWith("group::") && !extended) {
                entries.add("group::" + permissions.substring(3, 6));
                groupSeen = true;
            } else if (trimmed.startsWith("mask::") && extended) {
                entries.add("mask::" + permissions.substring(3, 6));
                maskSeen = true;
            } else if (trimmed.startsWith("other::")) {
                entries.add("other::" + permissions.substring(6, 9));
                otherSeen = true;
            } else {
                entries.add(trimmed);
                if (trimmed.startsWith("group::")) groupSeen = true;
            }
        }
        if (!userSeen) entries.add("user::" + permissions.substring(0, 3));
        if (!groupSeen) entries.add("group::" + permissions.substring(3, 6));
        if (extended && !maskSeen) entries.add("mask::" + permissions.substring(3, 6));
        if (!otherSeen) entries.add("other::" + permissions.substring(6, 9));
        return String.join(",", entries);
    }

    private static boolean isExtendedAcl(String acl) {
        if (acl == null || acl.isBlank()) {
            return false;
        }
        for (String entry : acl.split(",")) {
            String value = entry.trim();
            if (value.startsWith("default:") || value.startsWith("mask::")) {
                return true;
            }
            if ((value.startsWith("user:") && !value.startsWith("user::"))
                    || (value.startsWith("group:") && !value.startsWith("group::"))) {
                return true;
            }
        }
        return false;
    }

    private static Response validateDataLakeConditions(AzureRequest request, Optional<StoredObject> object) {
        String ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH);
        if (ifMatch != null && object.map(StoredObject::etag)
                .filter(etag -> etagMatches(ifMatch, etag)).isEmpty()) {
            return new AzureErrorResponse("ConditionNotMet",
                    "The condition specified using HTTP conditional header(s) is not met.")
                    .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
        }
        String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null && object.map(StoredObject::etag)
                .filter(etag -> etagMatches(ifNoneMatch, etag)).isPresent()) {
            return new AzureErrorResponse("ConditionNotMet",
                    "The condition specified using HTTP conditional header(s) is not met.")
                    .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
        }
        return null;
    }

    private static void putIfHeaderPresent(
            AzureRequest request, Map<String, String> metadata, String header, String metadataKey) {
        String value = request.headers().getHeaderString(header);
        if (value != null && !value.isBlank()) {
            metadata.put(metadataKey, value);
        }
    }

    private static void copyIfPresent(Map<String, String> source, Map<String, String> target, String key) {
        if (source.containsKey(key)) {
            target.put(key, source.get(key));
        }
    }

    private static String headerOrEmpty(AzureRequest request, String name) {
        String value = request.headers().getHeaderString(name);
        return value == null ? "" : value;
    }

    private static Instant effectiveLastModified(StoredObject object) {
        return object.lastModified() == null || object.lastModified().equals(Instant.EPOCH)
                ? Instant.now() : object.lastModified();
    }

    private static String effectiveEtag(StoredObject object, String key) {
        return object.etag() == null || object.etag().isBlank()
                ? "implicit-" + Integer.toHexString(key.hashCode()) : object.etag();
    }

    private record DataLakePathState(
            String key, StoredObject object, boolean directory, boolean implicit, boolean root) {}

    /**
     * ADLS Gen2 Path Rename (Path - Create with x-ms-rename-source).
     *
     * <p>Hadoop ABFS 3.3.4 sends a PUT to the destination path with a URL-encoded
     * {@code x-ms-rename-source: /{filesystem}/{sourcePath}} header and
     * {@code If-None-Match: *}. Spark's FileOutputCommitter uses directory renames
     * extensively, and its source task directory may be implicit (only descendant
     * objects exist). The move therefore operates on the complete storage-key prefix
     * and applies all puts/deletes in one storage batch.
     */
    private Response renameDataLakePath(
            AzureRequest request,
            String destinationFilesystem,
            String destinationPath,
            String renameSourceHeader
    ) {
        String contentLengthHeader = request.headers().getHeaderString(HttpHeaders.CONTENT_LENGTH);
        if (contentLengthHeader != null) {
            try {
                if (Long.parseLong(contentLengthHeader) != 0L) {
                    return new AzureErrorResponse("ContentLengthMustBeZero",
                            "The Content-Length request header must be zero.")
                            .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
                }
            } catch (NumberFormatException e) {
                return new AzureErrorResponse("InvalidHeaderValue",
                        "The value for one of the HTTP headers is not in the correct format.")
                        .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
        }

        RenameSource source = parseDataLakeRenameSource(renameSourceHeader);
        if (source == null) {
            return new AzureErrorResponse("InvalidSourceUri", "The source URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        String renameMode = request.queryParams().get("mode");
        if (renameMode != null && !"posix".equals(renameMode) && !"legacy".equals(renameMode)) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        String normalizedDestination = normalizeDataLakePath(destinationPath);
        if (normalizedDestination == null) {
            return new AzureErrorResponse("InvalidDestinationPath",
                    "The specified path, or an element of the path, exists and its resource type is invalid for this operation.")
                    .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
        }

        if (source.filesystem().equals(destinationFilesystem)
                && (source.path().equals(normalizedDestination)
                || normalizedDestination.startsWith(source.path() + "/"))) {
            return new AzureErrorResponse("InvalidRenameSourcePath",
                    "The source directory cannot be the same as the destination directory, nor can the destination be a subdirectory of the source directory.")
                    .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
        }

        return write(request, () -> renameDataLakePathLocked(
                request, source, destinationFilesystem, normalizedDestination));
    }

    private Response renameDataLakePathLocked(
            AzureRequest request,
            RenameSource source,
            String destinationFilesystem,
            String destinationPath
    ) {
        if (store.get(nsKey(request.accountName(), destinationFilesystem)).isEmpty()
                || store.get(nsKey(request.accountName(), source.filesystem())).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        String destinationParent = parentDataLakePath(destinationPath);
        if (destinationParent != null) {
            DataLakePathOperations.DeletePlan parent = dataLakePathOperations.planDelete(
                    request.accountName(), destinationFilesystem, destinationParent);
            if (!parent.exists()) {
                return new AzureErrorResponse("RenameDestinationParentPathNotFound",
                        "The parent directory of the destination path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            if (!parent.directory()) {
                return new AzureErrorResponse("InvalidDestinationPath",
                        "The specified path, or an element of the path, exists and its resource type is invalid for this operation.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
        }

        DataLakePathOperations.RenamePlan plan = dataLakePathOperations.planRename(
                request.accountName(),
                source.filesystem(),
                source.path(),
                destinationFilesystem,
                destinationPath);

        if (!plan.exists()) {
            return new AzureErrorResponse("SourcePathNotFound",
                    "The source path for a rename operation does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        Response sourceConditionFailure = validateDataLakeRenameSourceConditions(request, plan);
        if (sourceConditionFailure != null) {
            return sourceConditionFailure;
        }

        DataLakePathOperations.DeletePlan destination = dataLakePathOperations.planDelete(
                request.accountName(), destinationFilesystem, destinationPath);

        Response conditionFailure = validateDataLakeRenameDestinationConditions(request, destination);
        if (conditionFailure != null) {
            return conditionFailure;
        }

        if (destination.exists()) {
            if (plan.directory() != destination.directory()) {
                return new AzureErrorResponse("InvalidSourceOrDestinationResourceType",
                        "The source and destination resource type must be identical.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            if (destination.nonEmptyDirectory()) {
                return new AzureErrorResponse("DirectoryNotEmpty",
                        "The destination directory is not empty.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
        }

        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        Instant renamedAt = Instant.now();
        String destinationObjectPrefix = request.accountName() + "/" + destinationFilesystem + "/";

        for (String sourceKey : plan.sourceKeys()) {
            StoredObject sourceObject = store.get(sourceKey).orElse(null);
            if (sourceObject == null) {
                return new AzureErrorResponse("SourcePathNotFound",
                        "The source path for a rename operation does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            String destinationKey = plan.destinationKeyFor(sourceKey);
            if (!versions.accepts(request.accountName(), destinationKey, store.get(destinationKey),
                    sourceObject.metadata().getOrDefault("BlobType", "BlockBlob"))) {
                return invalidBlobType().toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            String movedPath = destinationKey.substring(destinationObjectPrefix.length());
            Map<String, String> metadata = new HashMap<>(sourceObject.metadata());
            metadata.put("Name", movedPath);
            metadata.remove(BlobVersions.ID_KEY);
            String etag = etags.next();

            puts.put(destinationKey,
                    new StoredObject(movedPath, sourceObject.data(), metadata, renamedAt, etag));
            deletes.add(sourceKey);
        }

        // A non-conditional rename overwrites an existing file or empty directory.
        if (destination.exists()) {
            if (destination.exactKey() != null && destination.exactObject() != null) {
                deletes.add(destination.exactKey());
            }
            deletes.addAll(destination.descendantKeys());
            deletes.addAll(dataLakeAppendKeys(request.accountName(), destinationFilesystem, destinationPath,
                    destination.directory()));
        }

        // Preserve any staged ADLS append data if a file/directory is renamed while
        // uncommitted chunks exist. Spark normally flushes before rename, but moving the
        // staging namespace keeps the emulator's path state internally coherent.
        String sourceAppendBase = DATALAKE_APPEND_PREFIX + request.accountName() + "/"
                + source.filesystem() + "/" + source.path();
        String destinationAppendBase = DATALAKE_APPEND_PREFIX + request.accountName() + "/"
                + destinationFilesystem + "/" + destinationPath;
        for (String appendKey : dataLakeAppendKeys(request.accountName(), source.filesystem(), source.path(),
                plan.directory())) {
            StoredObject chunk = store.get(appendKey).orElse(null);
            if (chunk == null) {
                continue;
            }
            String movedAppendKey = destinationAppendBase + appendKey.substring(sourceAppendBase.length());
            puts.put(movedAppendKey, chunk);
            deletes.add(appendKey);
        }

        store.apply(StorageBatch.of(puts, deletes));

        StoredObject destinationRoot = puts.get(plan.destinationKey());
        String etag = destinationRoot != null
                ? destinationRoot.etag()
                : "implicit-" + Integer.toHexString(plan.destinationKey().hashCode());

        return Response.status(Response.Status.CREATED)
                .header("Last-Modified", RFC1123_DATE_TIME.format(renamedAt))
                .header("ETag", etag)
                .header("x-ms-request-server-encrypted", "true")
                .header(HttpHeaders.CONTENT_LENGTH, 0)
                .build();
    }

    private Response validateDataLakeRenameSourceConditions(
            AzureRequest request,
            DataLakePathOperations.RenamePlan source
    ) {
        StoredObject exact = source.exactObject();
        String ifNoneMatch = request.headers().getHeaderString("x-ms-source-if-none-match");
        if (ifNoneMatch != null) {
            if ("*".equals(ifNoneMatch.trim()) && source.exists()) {
                return new AzureErrorResponse("SourceConditionNotMet",
                        "The source condition specified using HTTP conditional header(s) is not met.")
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
            if (exact != null && etagMatches(ifNoneMatch, exact.etag())) {
                return new AzureErrorResponse("SourceConditionNotMet",
                        "The source condition specified using HTTP conditional header(s) is not met.")
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
        }

        String ifMatch = request.headers().getHeaderString("x-ms-source-if-match");
        if (ifMatch != null && (exact == null || !etagMatches(ifMatch, exact.etag()))) {
            return new AzureErrorResponse("SourceConditionNotMet",
                    "The source condition specified using HTTP conditional header(s) is not met.")
                    .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
        }
        return null;
    }

    private Response validateDataLakeRenameDestinationConditions(
            AzureRequest request,
            DataLakePathOperations.DeletePlan destination
    ) {
        String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null) {
            if ("*".equals(ifNoneMatch.trim()) && destination.exists()) {
                return new AzureErrorResponse("ConditionNotMet",
                        "The condition specified using HTTP conditional header(s) is not met.")
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
            if (destination.exactObject() != null
                    && etagMatches(ifNoneMatch, destination.exactObject().etag())) {
                return new AzureErrorResponse("ConditionNotMet",
                        "The condition specified using HTTP conditional header(s) is not met.")
                        .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
        }

        String ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH);
        if (ifMatch != null && (destination.exactObject() == null
                || !etagMatches(ifMatch, destination.exactObject().etag()))) {
            return new AzureErrorResponse("ConditionNotMet",
                    "The condition specified using HTTP conditional header(s) is not met.")
                    .toDataLakeJsonResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
        }
        return null;
    }

    /**
     * The filesystem and path an {@code x-ms-rename-source} names, or null when it is malformed: no filesystem or
     * path, or a path or query (the source's SAS) that does not percent-decode.
     */
    static RenameSource parseDataLakeRenameSource(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            int queryStart = header.indexOf('?');
            if (queryStart >= 0) {
                CopySource.queryParameters(header.substring(queryStart + 1));
            }
            String encodedPath = queryStart >= 0 ? header.substring(0, queryStart) : header;
            String decoded = URLDecoder.decode(encodedPath, StandardCharsets.UTF_8);
            while (decoded.startsWith("/")) {
                decoded = decoded.substring(1);
            }
            String[] parts = decoded.split("/", 2);
            if (parts.length != 2 || parts[0].isBlank()) {
                return null;
            }
            String normalizedPath = normalizeDataLakePath(parts[1]);
            return normalizedPath == null ? null : new RenameSource(parts[0], normalizedPath);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalizeDataLakePath(String path) {
        if (path == null) {
            return null;
        }
        String normalized = path;
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && !normalized.isEmpty()) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        while (normalized.contains("//")) {
            normalized = normalized.replace("//", "/");
        }
        return normalized.isEmpty() ? null : normalized;
    }

    private static String parentDataLakePath(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? null : path.substring(0, slash);
    }

    record RenameSource(String filesystem, String path) {}

    /**
     * ADLS Gen2 Get Path Properties / Get Status.
     *
     * Hadoop ABFS uses HEAD ?action=getStatus for FileSystem.exists()/getFileStatus().
     * A directory may be implicit (no marker object) as long as descendants exist, so this
     * cannot be implemented as a plain Blob HEAD lookup.
     */
    private Response getDataLakePathStatus(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeRead(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        String normalizedPath = normalizeDataLakePath(path);
        String key = objKey(request.accountName(), filesystem, normalizedPath);
        Optional<StoredObject> exact = store.get(key);
        List<StoredObject> descendants = List.of();
        boolean directory;
        StoredObject source;

        if (exact.isPresent()) {
            source = exact.get();
            directory = "directory".equals(source.metadata().get("DataLakeResourceType"));
        } else {
            String prefix = key + "/";
            descendants = store.scan(candidate -> candidate.startsWith(prefix));
            descendants = descendants.stream()
                    .filter(object -> !isDataLakeInternalStoredObject(object))
                    .toList();
            if (descendants.isEmpty()) {
                return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            directory = true;
            source = descendants.stream()
                    .max(Comparator.comparing(StoredObject::lastModified))
                    .orElse(NS_SENTINEL);
        }

        long contentLength = directory ? 0 : source.data().length;
        String etag = exact.map(StoredObject::etag)
                .orElseGet(() -> "implicit-" + Integer.toHexString(key.hashCode()));
        Instant lastModified = source.lastModified().equals(Instant.EPOCH) ? Instant.now() : source.lastModified();

        boolean implicitDirectory = directory && exact.isEmpty();
        Map<String, String> metadata = implicitDirectory
                ? defaultDataLakeMetadata(normalizedPath, true, null)
                : new HashMap<>(source.metadata());
        String customerProvidedKeySha256 = metadata.get(CUSTOMER_PROVIDED_KEY_SHA256);
        if (customerProvidedKeySha256 != null) {
            String customerProvidedKey = request.headers().getHeaderString("x-ms-encryption-key");
            if (customerProvidedKey == null) {
                return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                        "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            if (!customerProvidedKeySha256.equals(
                    request.headers().getHeaderString("x-ms-encryption-key-sha256"))) {
                return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                        "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
        }
        ensureDataLakeDefaults(metadata, directory);
        Response.ResponseBuilder builder = Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(lastModified))
                .header("ETag", etag)
                .header(HttpHeaders.CONTENT_LENGTH, contentLength)
                .header("x-ms-resource-type", directory ? "directory" : "file")
                .header("x-ms-owner", metadata.getOrDefault(DATALAKE_OWNER_KEY, DATALAKE_OWNER))
                .header("x-ms-group", metadata.getOrDefault(DATALAKE_GROUP_KEY, DATALAKE_GROUP))
                .header("x-ms-permissions", metadata.getOrDefault(DATALAKE_PERMISSIONS_KEY, directory
                        ? DATALAKE_DIRECTORY_PERMISSIONS
                        : DATALAKE_FILE_PERMISSIONS))
                .header("x-ms-request-server-encrypted", "true");
        if (!implicitDirectory) {
            // An implicit directory has no stored object, so no creation time to report
            builder.header("x-ms-creation-time", RFC1123_DATE_TIME.format(creationTime(source)));
        }
        if (customerProvidedKeySha256 != null) {
            builder.header("x-ms-encryption-key-sha256", customerProvidedKeySha256);
        }
        if (request.queryParams().get("action") == null) {
            builder.header("x-ms-properties", metadata.getOrDefault(DATALAKE_PROPERTIES_KEY, ""));
            addUserMetadataHeaders(builder, metadata);
        }
        leaseService.addLeaseHeaders(builder, key);

        return builder.build();
    }

    /**
     * ADLS Gen2 Append Data. Hadoop 3.3.x sends this as HTTP PUT with
     * X-Http-Method-Override: PATCH and action=append.
     *
     * Chunks are staged under an internal key so asynchronous/out-of-order ABFS uploads do not
     * become visible until Flush commits a contiguous byte range.
     */
    private Response appendDataLakePath(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeWrite(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        Long position = parseNonNegativeLong(request.queryParams().get("position"));
        if (position == null) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        try {
            byte[] data = request.bodyStream().readAllBytes();
            return write(request, () -> {
                String key = objKey(request.accountName(), filesystem, path);
                Optional<StoredObject> existing = store.get(key);
                if (existing.isEmpty()) {
                    return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                            .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
                }
                if ("directory".equals(existing.get().metadata().get("DataLakeResourceType"))) {
                    return new AzureErrorResponse("InvalidSourceOrDestinationResourceType",
                            "The source and destination resource type must be identical.")
                            .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
                }

                String customerProvidedKeySha256 =
                        existing.get().metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
                if (customerProvidedKeySha256 != null) {
                    String customerProvidedKey = request.headers().getHeaderString("x-ms-encryption-key");
                    if (customerProvidedKey == null) {
                        return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                                "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                                .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
                    }
                    String requestKeySha256 = request.headers().getHeaderString("x-ms-encryption-key-sha256");
                    String calculatedKeySha256 = customerProvidedKeySha256(customerProvidedKey);
                    if (calculatedKeySha256 == null || !calculatedKeySha256.equals(requestKeySha256)) {
                        return new AzureErrorResponse("InvalidHeaderValue",
                                "The value for one of the HTTP headers is not in the correct format.")
                                .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
                    }
                    if (!customerProvidedKeySha256.equals(requestKeySha256)) {
                        return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                                "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                                .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
                    }
                }

                // Path_AppendData declares no conditional header, so it keeps the ETag and tag checks it had and
                // takes on none of the write date and combination rules.
                Response conditionFailure = validateEtagAndTagConditions(request, existing);
                if (conditionFailure != null) {
                    return conditionFailure;
                }
                Response leaseFailure = leaseService.validateDataLakeWrite(request, key);
                if (leaseFailure != null) {
                    return leaseFailure;
                }

                if ("AppendBlob".equalsIgnoreCase(existing.get().metadata().get("BlobType"))) {
                    if (position != existing.get().data().length) {
                        return new AzureErrorResponse("InvalidQueryParameterValue",
                                "The append position does not match the current length of the append blob.")
                                .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
                    }
                    byte[] committed = Arrays.copyOf(existing.get().data(), existing.get().data().length + data.length);
                    System.arraycopy(data, 0, committed, existing.get().data().length, data.length);
                    Map<String, String> metadata = new HashMap<>(existing.get().metadata());
                    metadata.put(DATALAKE_RESOURCE_TYPE_KEY, "file");
                    metadata.put("Name", path);
                    String etag = etags.next();
                    Instant now = Instant.now();
                    store.put(key, new StoredObject(path, committed, metadata, now, etag));
                    boolean flush = Boolean.parseBoolean(request.queryParams().getOrDefault("flush", "false"));
                    return Response.status(flush ? Response.Status.OK : Response.Status.ACCEPTED)
                            .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                            .header("ETag", etag)
                            .header("Content-Length", 0)
                            .build();
                }

                String stageKey = dataLakeAppendChunkKey(request.accountName(), filesystem, path, position);
                Map<String, String> metadata = Map.of(
                        "DataLakeAppendPosition", Long.toString(position),
                        "Name", path);
                store.put(stageKey, new StoredObject(path, data, metadata, Instant.now(), etags.next()));

                if (Boolean.parseBoolean(request.queryParams().getOrDefault("flush", "false"))) {
                    return flushDataLakePathLocked(request, filesystem, path, position + data.length);
                }

                return Response.status(Response.Status.ACCEPTED)
                        .header("Content-Length", 0)
                        .build();
            });
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    /** ADLS Gen2 Flush Data (HTTP PATCH or PUT + X-Http-Method-Override: PATCH, action=flush). */
    private Response flushDataLakePath(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeWrite(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        Long position = parseNonNegativeLong(request.queryParams().get("position"));
        if (position == null) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        return write(request, () -> flushDataLakePathLocked(request, filesystem, path, position));
    }

    private Response flushDataLakePathLocked(AzureRequest request, String filesystem, String path, long position) {
        String key = objKey(request.accountName(), filesystem, path);
        Optional<StoredObject> existing = store.get(key);
        if (existing.isEmpty()) {
            return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        StoredObject current = existing.get();
        if ("directory".equals(current.metadata().get("DataLakeResourceType"))) {
            return new AzureErrorResponse("InvalidFlushOperation",
                    "The specified resource cannot be flushed as a file.")
                    .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
        }

        String customerProvidedKeySha256 = current.metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
        if (customerProvidedKeySha256 != null) {
            String customerProvidedKey = request.headers().getHeaderString("x-ms-encryption-key");
            if (customerProvidedKey == null) {
                return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                        "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
            String requestKeySha256 = request.headers().getHeaderString("x-ms-encryption-key-sha256");
            String calculatedKeySha256 = customerProvidedKeySha256(customerProvidedKey);
            if (calculatedKeySha256 == null || !calculatedKeySha256.equals(requestKeySha256)) {
                return new AzureErrorResponse("InvalidHeaderValue",
                        "The value for one of the HTTP headers is not in the correct format.")
                        .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            if (!customerProvidedKeySha256.equals(requestKeySha256)) {
                return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                        "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }
        }

        Response conditionFailure = validateBlobConditions(request, existing);
        if (conditionFailure != null) {
            return conditionFailure;
        }
        Response leaseFailure = leaseService.validateDataLakeWrite(request, key);
        if (leaseFailure != null) {
            return leaseFailure;
        }

        if ("AppendBlob".equalsIgnoreCase(current.metadata().get("BlobType"))) {
            if (position != current.data().length) {
                return new AzureErrorResponse("InvalidFlushPosition",
                        "The position query parameter value must equal the current append blob length.")
                        .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(current.lastModified()))
                    .header("ETag", current.etag())
                    .header("x-ms-request-server-encrypted", "true")
                    .header("Content-Length", 0)
                    .build();
        }

        String stagePrefix = dataLakeAppendChunkPrefix(request.accountName(), filesystem, path);
        List<StoredObject> chunks = store.scan(candidate -> candidate.startsWith(stagePrefix)).stream()
                .sorted(Comparator.comparingLong(BlobServiceHandler::dataLakeAppendPosition))
                .toList();

        long committedLength = current.data().length;
        long coveredThrough = Math.min(committedLength, position);
        for (StoredObject chunk : chunks) {
            long start = dataLakeAppendPosition(chunk);
            long end = start + chunk.data().length;
            if (start > coveredThrough && start < position) {
                return new AzureErrorResponse("InvalidFlushPosition",
                        "The uploaded data is not contiguous or the position query parameter value is not equal "
                                + "to the length of the file after appending the uploaded data.")
                        .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            if (start <= coveredThrough) {
                coveredThrough = Math.max(coveredThrough, Math.min(end, position));
            }
        }
        if (coveredThrough < position) {
            return new AzureErrorResponse("InvalidFlushPosition",
                    "The uploaded data is not contiguous or the position query parameter value is not equal "
                            + "to the length of the file after appending the uploaded data.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        if (position > Integer.MAX_VALUE) {
            return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                    "One of the query parameters specified in the request URI is outside the permissible range.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        byte[] committed = Arrays.copyOf(current.data(), Math.toIntExact(position));
        for (StoredObject chunk : chunks) {
            long start = dataLakeAppendPosition(chunk);
            if (start >= position) {
                continue;
            }
            int copyLength = Math.toIntExact(Math.min((long) chunk.data().length, position - start));
            System.arraycopy(chunk.data(), 0, committed, Math.toIntExact(start), copyLength);
        }

        Map<String, String> metadata = new HashMap<>(current.metadata());
        metadata.put("DataLakeResourceType", "file");
        metadata.put("Name", path);
        metadata.remove(BlobVersions.ID_KEY);
        String etag = etags.next();
        store.put(key, new StoredObject(path, committed, metadata, Instant.now(), etag));

        boolean retainUncommitted = Boolean.parseBoolean(
                request.queryParams().getOrDefault("retainUncommittedData", "false"));
        if (!retainUncommitted) {
            store.keys().stream()
                    .filter(candidate -> candidate.startsWith(stagePrefix))
                    .toList()
                    .forEach(store::delete);
        } else {
            store.scan(candidate -> candidate.startsWith(stagePrefix)).stream()
                    .filter(chunk -> dataLakeAppendPosition(chunk) + chunk.data().length <= position)
                    .map(chunk -> dataLakeAppendChunkKey(request.accountName(), filesystem, path,
                            dataLakeAppendPosition(chunk)))
                    .toList()
                    .forEach(store::delete);
        }

        return Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(Instant.now()))
                .header("ETag", etag)
                .header("x-ms-request-server-encrypted", "true")
                .header("Content-Length", 0)
                .build();
    }

    private static Long parseNonNegativeLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long dataLakeAppendPosition(StoredObject chunk) {
        return Long.parseLong(chunk.metadata().get("DataLakeAppendPosition"));
    }

    private static String dataLakeAppendChunkPrefix(String account, String filesystem, String path) {
        return DATALAKE_APPEND_PREFIX + account + "/" + filesystem + "/" + path + ":pos:";
    }

    private static String dataLakeAppendChunkKey(
            String account, String filesystem, String path, long position) {
        return dataLakeAppendChunkPrefix(account, filesystem, path) + String.format(Locale.ROOT, "%020d", position);
    }

    private void clearDataLakeAppendChunks(String account, String filesystem, String path) {
        String prefix = dataLakeAppendChunkPrefix(account, filesystem, path);
        store.keys().stream()
                .filter(candidate -> candidate.startsWith(prefix))
                .toList()
                .forEach(store::delete);
    }

    /** The staged appends of a path and, for a directory, of every path under it. */
    private List<String> dataLakeAppendKeys(String account, String filesystem, String path, boolean directory) {
        String base = DATALAKE_APPEND_PREFIX + account + "/" + filesystem + "/" + path;
        return store.keys().stream()
                .filter(key -> key.startsWith(base + ":pos:") || directory && key.startsWith(base + "/"))
                .sorted()
                .toList();
    }

    private static boolean isDataLakeInternalStoredObject(StoredObject object) {
        return object.metadata().containsKey("DataLakeAppendPosition");
    }

    private void applySasResponseOverrides(Response.ResponseBuilder rb, AzureRequest request) {
        if (request.authContext() == null || request.authContext().storageSas().isEmpty()) {
            return;
        }
        StorageSasToken sas = request.authContext().storageSas().get();
        overrideHeader(rb, HttpHeaders.CACHE_CONTROL, sas.cacheControl());
        overrideHeader(rb, "Content-Disposition", sas.contentDisposition());
        overrideHeader(rb, HttpHeaders.CONTENT_ENCODING, sas.contentEncoding());
        overrideHeader(rb, HttpHeaders.CONTENT_LANGUAGE, sas.contentLanguage());
        overrideHeader(rb, HttpHeaders.CONTENT_TYPE, sas.contentType());
    }

    private static void overrideHeader(Response.ResponseBuilder rb, String name, String value) {
        if (value != null) {
            rb.header(name, null).header(name, value);
        }
    }

    private Response getBlob(AzureRequest request, String containerName, String blobName, boolean headOnly) {
        Response authFailure = authorizeRead(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        Optional<StoredObject> object = blobName.equals("/") && isHierarchicalNamespaceEnabled(request.accountName())
                ? readContainer(nsKey(request.accountName(), containerName))
                : findBlob(request, containerName, blobName);
        if (object.isEmpty() && isHierarchicalNamespaceEnabled(request.accountName())) {
            DataLakePathState state = resolveDataLakePath(request.accountName(), containerName, blobName);
            if (state != null && state.directory()) {
                object = Optional.of(state.object());
            }
        }

        if (object.isEmpty()) {
            return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        StoredObject so = object.get();
        Response conditionFailure = validateReadConditions(request, so);
        if (conditionFailure != null) {
            return conditionFailure;
        }

        Response keyFailure = validateCustomerProvidedKey(so,
                request.headers().getHeaderString("x-ms-encryption-key"),
                request.headers().getHeaderString("x-ms-encryption-key-sha256"));
        if (keyFailure != null) {
            return keyFailure;
        }
        long totalSize = so.data().length;
        String rangeHeader = request.headers().getHeaderString("x-ms-range");
        if (rangeHeader == null) rangeHeader = request.headers().getHeaderString("Range");

        long rangeStart = 0;
        long rangeEnd   = totalSize - 1;
        boolean isRangeRequest = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String[] parts = rangeHeader.substring(6).split("-", 2);
            try {
                rangeStart = Long.parseLong(parts[0]);
                rangeEnd   = parts.length > 1 && !parts[1].isEmpty()
                        ? Long.parseLong(parts[1]) : totalSize - 1;
                boolean emptyBlobFallbackRange = totalSize == 0 && rangeStart == 0
                        && parts.length > 1 && parts[1].equals("-1");
                if (emptyBlobFallbackRange) {
                    rangeEnd = -1;
                } else if (rangeStart < 0 || rangeStart >= totalSize) {
                    return Response.fromResponse(new AzureErrorResponse("InvalidRange",
                            "The range specified is invalid for the current size of the resource.")
                            .toXmlResponse(416))
                            .header("Content-Range", "bytes */" + totalSize)
                            .build();
                }
                if (!emptyBlobFallbackRange) {
                    rangeEnd = Math.min(rangeEnd, totalSize - 1);
                    isRangeRequest = true;
                }
            } catch (NumberFormatException e) {
                return new AzureErrorResponse("InvalidRange",
                        "The range specified is invalid.").toXmlResponse(416);
            }
        }

        long contentLength = rangeEnd - rangeStart + 1;
        Response.ResponseBuilder rb = (isRangeRequest ? Response.status(206) : Response.ok())
                .header("Last-Modified", RFC1123_DATE_TIME.format(so.lastModified()))
                .header("ETag", so.etag())
                .header("x-ms-blob-type", so.metadata().getOrDefault("BlobType", "BlockBlob"))
                .header(HttpHeaders.CONTENT_TYPE, usableContentType(so.metadata().get("Content-Type")))
                .header(HttpHeaders.CONTENT_LENGTH, contentLength)
                .header("x-ms-blob-content-length", totalSize)
                .header("Accept-Ranges", "bytes")
                // Get Blob always reports these. Strict SDK clients (e.g. the Azure SDK for C++)
                // read x-ms-creation-time and x-ms-server-encrypted unconditionally and throw when
                // they are absent.
                .header("x-ms-creation-time", RFC1123_DATE_TIME.format(creationTime(so)))
                .header("x-ms-server-encrypted", "true");
        String customerProvidedKeySha256 = so.metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
        if (customerProvidedKeySha256 != null) {
            rb.header("x-ms-encryption-key-sha256", customerProvidedKeySha256);
        }
        int tagCount = BlobTags.of(so.metadata()).size();
        if (tagCount > 0) {
            rb.header("x-ms-tag-count", tagCount);
        }
        if ("BlockBlob".equalsIgnoreCase(so.metadata().getOrDefault("BlobType", "BlockBlob"))) {
            String tier = so.metadata().get(ACCESS_TIER_KEY);
            if (tier == null) {
                rb.header("x-ms-access-tier", accountAccessTier(request.accountName()));
                rb.header("x-ms-access-tier-inferred", "true");
            } else {
                rb.header("x-ms-access-tier", tier);
                String changed = so.metadata().get(ACCESS_TIER_CHANGE_TIME_KEY);
                if (changed != null) {
                    rb.header("x-ms-access-tier-change-time", RFC1123_DATE_TIME.format(Instant.parse(changed)));
                }
            }
        }
        for (String header : BLOB_HTTP_PROPERTY_HEADERS.values()) {
            String value = so.metadata().get(header);
            if (value != null && !(isRangeRequest && "Content-MD5".equals(header))) {
                rb.header(header, value);
            }
        }
        applySasResponseOverrides(rb, request);
        addVersionHeaders(rb, request, containerName, blobName, so);
        leaseService.addLeaseHeaders(rb, objKey(request.accountName(), containerName, blobName));
        if (isRangeRequest) {
            rb.header("Content-Range", String.format("bytes %d-%d/%d", rangeStart, rangeEnd, totalSize));
        }
        addUserMetadataHeaders(rb, so.metadata());

        if (!headOnly) {
            if (isRangeRequest) {
                // cast is safe: rangeStart/rangeEnd validated < totalSize which is bounded by int (byte[] length)
                rb.entity(Arrays.copyOfRange(so.data(), Math.toIntExact(rangeStart), Math.toIntExact(rangeEnd) + 1));
            } else {
                rb.entity(so.data());
            }
        }

        return rb.build();
    }

    /** {@code x-ms-version-id} of a version, and {@code x-ms-is-current-version} only for the current one. */
    private void addVersionHeaders(Response.ResponseBuilder rb, AzureRequest request, String containerName,
                                   String blobName, StoredObject blob) {
        String versionId = BlobVersions.idOf(blob);
        if (versionId == null || request.queryParams().containsKey("snapshot")) {
            return;
        }
        rb.header(VERSION_ID_HEADER, versionId);
        String key = objKey(request.accountName(), containerName, blobName);
        if (versions.isCurrent(key, versionId)) {
            rb.header("x-ms-is-current-version", "true");
        }
    }

    /** GET /{filesystem}/{path} through the DFS endpoint (ADLS Path - Read). */
    private Response readDataLakePath(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeRead(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (store.get(objKey(request.accountName(), filesystem, path)).isEmpty()) {
            return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        // Reuse Blob read/range/condition handling once DFS namespace semantics have been resolved.
        return getBlob(request, filesystem, path, false);
    }

    private Response deleteDataLakePath(AzureRequest request, String filesystem, String path) {
        Response authFailure = authorizeDelete(request, filesystem, path);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        return leaseService.exclusively(() -> {
            DataLakePathOperations.DeletePlan plan =
                    dataLakePathOperations.planDelete(request.accountName(), filesystem, path);

            if (!plan.exists()) {
                return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                        .toDataLakeJsonResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            boolean recursive = Boolean.parseBoolean(request.queryParams().getOrDefault("recursive", "false"));
            if (plan.nonEmptyDirectory() && !recursive) {
                return new AzureErrorResponse("DirectoryNotEmpty",
                        "The recursive query parameter value must be true to delete a non-empty directory.")
                        .toDataLakeJsonResponse(Response.Status.CONFLICT.getStatusCode());
            }

            if (plan.exactObject() != null) {
                Response conditionFailure = validateBlobConditions(request, Optional.of(plan.exactObject()));
                if (conditionFailure != null) {
                    return conditionFailure;
                }
                Response leaseFailure = leaseService.validateWrite(request, plan.exactKey());
                if (leaseFailure != null) {
                    return leaseFailure;
                }
            }

            for (String descendantKey : plan.descendantKeys()) {
                store.delete(descendantKey);
                leaseService.onBlobDeleted(descendantKey);
            }
            if (plan.exactObject() != null) {
                store.delete(plan.exactKey());
                leaseService.onBlobDeleted(plan.exactKey());
            }
            dataLakeAppendKeys(request.accountName(), filesystem, path, plan.directory()).forEach(store::delete);

            return Response.status(Response.Status.ACCEPTED).build();
        });
    }

    private Response appendBlock(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeAppend(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        try {
            byte[] appended = request.bodyStream().readAllBytes();
            return write(request, () -> {
                String key = objKey(request.accountName(), containerName, blobName);
                Optional<StoredObject> existing = store.get(key);
                if (existing.isEmpty()) {
                    return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                            .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
                }
                StoredObject blob = existing.get();
                if (!"AppendBlob".equals(blob.metadata().get("BlobType"))) {
                    return invalidBlobType().toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }
                Response conditionFailure = validateBlobConditions(request, existing);
                if (conditionFailure != null) {
                    return conditionFailure;
                }
                Response appendConditionFailure = validateAppendConditions(request, blob, appended.length);
                if (appendConditionFailure != null) {
                    return appendConditionFailure;
                }
                Response leaseFailure = leaseService.validateWrite(request, key);
                if (leaseFailure != null) {
                    return leaseFailure;
                }

                byte[] data = Arrays.copyOf(blob.data(), blob.data().length + appended.length);
                System.arraycopy(appended, 0, data, blob.data().length, appended.length);
                Map<String, String> metadata = new HashMap<>(blob.metadata());
                int blockCount = Integer.parseInt(metadata.getOrDefault("AppendBlockCount", "0")) + 1;
                metadata.put("AppendBlockCount", Integer.toString(blockCount));
                String etag = etags.next();
                Instant now = Instant.now();
                store.put(key, new StoredObject(blobName, data, metadata, now, etag));
                return Response.status(Response.Status.CREATED)
                        .header("Last-Modified", RFC1123_DATE_TIME.format(now))
                        .header("ETag", etag)
                        .header("x-ms-blob-append-offset", blob.data().length)
                        .header("x-ms-blob-committed-block-count", blockCount)
                        .header("x-ms-request-server-encrypted", "true")
                        .build();
            });
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    private static Response validateAppendConditions(AzureRequest request, StoredObject blob, int appendedLength) {
        String appendPosition = request.headers().getHeaderString("x-ms-blob-condition-appendpos");
        if (appendPosition != null) {
            Long expectedOffset = parseAppendCondition(appendPosition);
            if (expectedOffset == null) {
                return invalidAppendConditionHeader();
            }
            if (expectedOffset != blob.data().length) {
                return new AzureErrorResponse("AppendPositionConditionNotMet",
                        "The append position condition specified was not met.")
                        .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
        }

        String maxSize = request.headers().getHeaderString("x-ms-blob-condition-maxsize");
        if (maxSize != null) {
            Long maximumSize = parseAppendCondition(maxSize);
            if (maximumSize == null) {
                return invalidAppendConditionHeader();
            }
            if ((long) blob.data().length + appendedLength > maximumSize) {
                return new AzureErrorResponse("MaxBlobSizeConditionNotMet",
                        "The max blob size condition specified was not met.")
                        .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
        }
        return null;
    }

    private static Long parseAppendCondition(String value) {
        try {
            long parsed = Long.parseLong(value);
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Response invalidAppendConditionHeader() {
        return new AzureErrorResponse("InvalidHeaderValue",
                "The value for one of the HTTP headers is not in the correct format.")
                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    private Response deleteBlob(AzureRequest request, String containerName, String blobName) {
        boolean deletingSnapshot = request.queryParams().containsKey("snapshot");
        boolean deletingVersion = request.queryParams().containsKey(VERSION_ID_PARAMETER);
        if (deletingSnapshot && deletingVersion) {
            return cannotNameAVersion();
        }
        if (request.queryParams().containsKey(DELETE_TYPE_PARAMETER)) {
            return deletePermanently(request, containerName, blobName);
        }
        Response authFailure = deletingVersion
                ? authorizeDeleteVersion(request, containerName, blobName)
                : authorizeDelete(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        return leaseService.exclusively(() -> {
            softDelete.dropExpired();
            String deleteSnapshots = request.headers().getHeaderString("x-ms-delete-snapshots");
            if ((deletingSnapshot || deletingVersion) && deleteSnapshots != null) {
                return new AzureErrorResponse("InvalidHeaderValue",
                        "The x-ms-delete-snapshots header is not supported when deleting a blob snapshot or version.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            Optional<StoredObject> object = findBlob(request, containerName, blobName);
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response conditionFailure = validateBlobConditions(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            String key = blobKey(request, containerName, blobName);
            boolean deletingCurrent = key.equals(objKey(request.accountName(), containerName, blobName));
            if (deletingVersion && deletingCurrent) {
                return new AzureErrorResponse("OperationNotAllowedOnRootBlob",
                        "The current version of a blob cannot be deleted by its version ID.")
                        .toXmlResponse(Response.Status.FORBIDDEN.getStatusCode());
            }
            Response leaseFailure = leaseService.validateWrite(request, key);
            if (leaseFailure != null) {
                return leaseFailure;
            }

            if (deletingCurrent) {
                List<String> snapshots = snapshotKeys(request.accountName(), containerName, blobName);
                if (!snapshots.isEmpty() && deleteSnapshots == null) {
                    return new AzureErrorResponse("SnapshotsPresent",
                            "The blob has snapshots and cannot be deleted without specifying x-ms-delete-snapshots.")
                            .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }
                if (deleteSnapshots != null && !"include".equalsIgnoreCase(deleteSnapshots)
                        && !"only".equalsIgnoreCase(deleteSnapshots)) {
                    return new AzureErrorResponse("InvalidHeaderValue",
                            "The value for one of the HTTP headers is not in the correct format.")
                            .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
                }
                if ("include".equalsIgnoreCase(deleteSnapshots) || "only".equalsIgnoreCase(deleteSnapshots)) {
                    boolean kept = softDelete.delete(request.accountName(), snapshots);
                    if ("only".equalsIgnoreCase(deleteSnapshots)) {
                        return deleted(kept);
                    }
                }
            }
            boolean kept = deletingCurrent
                    ? versions.deleteCurrent(request.accountName(), key, object.get())
                    : softDelete.delete(request.accountName(), Set.of(key));
            leaseService.onBlobDeleted(key);
            return deleted(kept);
        });
    }

    /** Accepted, with {@code x-ms-delete-type-permanent: false} when what was deleted is soft-deleted. */
    private static Response deleted(boolean kept) {
        return Response.status(Response.Status.ACCEPTED)
                .header(DELETE_TYPE_PERMANENT_HEADER, kept ? "false" : null)
                .build();
    }

    /**
     * Delete Blob with {@code deletetype=permanent}, which removes a soft-deleted snapshot or version before its
     * retention ends. Learn answers 409 when the account does not allow it, when the request names neither, and when
     * the one it names is not soft-deleted.
     */
    private Response deletePermanently(AzureRequest request, String containerName, String blobName) {
        if (!"permanent".equalsIgnoreCase(request.queryParams().get(DELETE_TYPE_PARAMETER))) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        Optional<Response> authFailure = storageSas(request).flatMap(token ->
                sasAuthorization.authorizePermanentDelete(request, containerName, blobName, token));
        if (authFailure.isPresent()) {
            return authFailure.get();
        }
        return leaseService.exclusively(() -> {
            boolean allowed = softDelete.policy(request.accountName())
                    .filter(BlobDeleteRetention::allowPermanentDelete).isPresent();
            String key = blobKey(request, containerName, blobName);
            boolean namesBlob = key.equals(objKey(request.accountName(), containerName, blobName));
            Optional<StoredObject> object = softDelete.find(key).filter(deleted -> blobName.equals(deleted.key()));
            if (!allowed || namesBlob || object.isEmpty()) {
                return new AzureErrorResponse("BlobOperationNotSupported",
                        "The operation is not supported in this scenario.")
                        .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
            }
            Response conditionFailure = validateBlobConditions(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            softDelete.purge(key);
            return Response.status(Response.Status.ACCEPTED).header(DELETE_TYPE_PERMANENT_HEADER, "true").build();
        });
    }

    /**
     * Undelete Blob: restores the soft-deleted blob with its soft-deleted snapshots and versions, and changes nothing
     * when there are none. Learn has a SAS for it be one on the container.
     */
    private Response undeleteBlob(AzureRequest request, String containerName, String blobName) {
        if (isHierarchicalNamespaceEnabled(request.accountName())) {
            return notImplemented();
        }
        Response authFailure = authorizeWrite(request, containerName, null);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                return containerNotFound();
            }
            softDelete.dropExpired();
            String key = objKey(request.accountName(), containerName, blobName);
            versions.undelete(key);
            if (store.get(key).isEmpty() && snapshotKeys(request.accountName(), containerName, blobName).isEmpty()
                    && versions.previous(key).stream().noneMatch(version -> blobName.equals(version.key()))) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            return Response.ok().build();
        });
    }

    // ── Blob Batch ──────────────────────────────────────────────────────────────

    /**
     * Blob Batch: {@code POST /{container}?restype=container&comp=batch} over one container, or
     * {@code POST /?restype=service&comp=batch} over the account. Each multipart sub-request is one
     * operation, and the single {@code 202 Accepted} they come back in reports each one's own status, so a
     * caller deleting a prefix sees which objects went and which were already gone.
     *
     * <p>Only Blob Delete is a sub-request operation: Set Blob Tier and Set Blob Expiry are not implemented
     * anywhere in this emulator, so a batch of them carries a single {@code 501 NotImplemented} error part
     * rather than per-object successes that change nothing.
     */
    private Response submitBatch(AzureRequest request, String containerName) {
        List<BlobBatch.SubRequest> subRequests;
        // A sub-request repeats the batch endpoint's own addressing, because the SDKs take each sub-request's target
        // from the path of the blob URL they were given, not from the account.
        boolean pathAddressed = !request.hostAddressed();
        try {
            subRequests = BlobBatch.parse(request.headers().getHeaderString(HttpHeaders.CONTENT_TYPE),
                    StorageControlBody.read(request, StorageControlBody.BATCH_LIMIT), request.accountName(),
                    containerName, pathAddressed);
        } catch (StorageControlBody.TooLargeException e) {
            return batchErrorPart(request, e.toResponse());
        } catch (IOException | JacksonException e) {
            return new AzureErrorResponse("InvalidInput", "One of the request inputs is not valid.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        } catch (BlobBatch.BlobBatchException e) {
            if (e.requiresDirectResponse()) {
                return e.toResponse();
            }
            return batchErrorPart(request, e.toResponse());
        }

        List<BlobBatch.Part> parts = new ArrayList<>(subRequests.size());
        for (BlobBatch.SubRequest subRequest : subRequests) {
            parts.add(new BlobBatch.Part(subRequest.contentId(), batchDelete(request, subRequest)));
        }
        return BlobBatch.accepted(parts);
    }

    /** A batch refused whole: {@code 202 Accepted} with the refusal as its only part, without a {@code Content-ID}. */
    private static Response batchErrorPart(AzureRequest request, Response refusal) {
        Response.ResponseBuilder errorPart = Response.fromResponse(refusal)
                .header("x-ms-request-id", UUID.randomUUID().toString())
                .header("Date", RFC1123_DATE_TIME.format(Instant.now()));
        String version = request.headers().getHeaderString("x-ms-version");
        if (version != null) {
            errorPart.header("x-ms-version", version);
        }
        return BlobBatch.accepted(List.of(new BlobBatch.Part(null, errorPart.build())));
    }

    /**
     * Runs one sub-request's Blob Delete as the standalone operation, in the batch's account and with the
     * batch's authorization: the sub-request's own headers and query carry its conditions, its
     * {@code x-ms-delete-snapshots} and its snapshot, exactly as they would on a plain delete. A sub-request has no
     * transport of its own: it arrived over the batch's, so its scheme is the batch's, and an
     * {@code X-Forwarded-Proto} in its own headers is not read.
     */
    private Response batchDelete(AzureRequest request, BlobBatch.SubRequest subRequest) {
        String path = subRequest.container() + "/" + subRequest.blob();
        boolean secure = "https".equals(RequestUrls.resolveScheme(request));
        AzureRequest unauthenticated = new AzureRequest("DELETE", request.accountName(), request.serviceType(), path,
                new SyntheticHttpHeaders(withoutForwardedProto(subRequest.headers())), InputStream.nullInputStream(),
                subRequest.singleQuery(), subRequest.query(), null, secure,
                request.host(), request.remoteAddress(), subRequest.rawPath(), null, request.authority())
                .withScope(request.scope()).withHostAddressed(request.hostAddressed());
        AzureRequest subRequestScope = unauthenticated.withAuthContext(subRequestAuth(request, unauthenticated));
        Response deleted = subRequestRefusal(subRequestScope, path)
                .orElseGet(() -> deleteBlob(subRequestScope, subRequest.container(), subRequest.blob()));
        // Each sub-response is a response in its own right, so it carries its own request id, version and
        // date: SDKs read x-ms-request-id per part, not from the batch's envelope. The version is the one
        // the sub-request sent, which is the one that operation ran under.
        String version = subRequest.headers().get("x-ms-version");
        if (version == null) {
            version = request.headers().getHeaderString("x-ms-version");
        }
        Response.ResponseBuilder subResponse = Response.fromResponse(deleted)
                .header("x-ms-request-id", UUID.randomUUID().toString())
                .header("Date", RFC1123_DATE_TIME.format(Instant.now()));
        if (version != null) {
            subResponse.header("x-ms-version", version);
        }
        return subResponse.build();
    }

    /** A sub-request's headers without {@code X-Forwarded-Proto}, which only the batch's own request may carry. */
    private static Map<String, String> withoutForwardedProto(Map<String, String> headers) {
        Map<String, String> kept = new LinkedHashMap<>();
        headers.forEach((name, value) -> {
            if (!"X-Forwarded-Proto".equalsIgnoreCase(name)) {
                kept.put(name, value);
            }
        });
        return kept;
    }

    /**
     * The credential a sub-request runs with. By default that is the batch's own. With
     * {@code parity-overrides.strict-storage-access} each sub-request is authenticated on its own, as Azure does: its
     * own {@code Authorization} header, signed over its own headers and path, or a SAS in its own URL. One that
     * carries neither runs with the batch's SAS, whose delete permission each sub-request's delete checks.
     */
    private AuthContext subRequestAuth(AzureRequest batch, AzureRequest subRequest) {
        if (!config.strictStorageAccess()) {
            return batch.authContext();
        }
        AuthContext own = authPipeline.resolve(subRequest);
        if (own.type() == AuthType.ANONYMOUS && batch.authContext() != null
                && batch.authContext().type() == AuthType.SAS) {
            return batch.authContext();
        }
        return own;
    }

    /** With {@code strict-storage-access}, the refusal of a sub-request whose own credential does not pass. */
    private Optional<Response> subRequestRefusal(AzureRequest subRequest, String path) {
        if (!config.strictStorageAccess()) {
            return Optional.empty();
        }
        AuthContext auth = subRequest.authContext();
        if (!auth.isValid()) {
            return Optional.of(AuthenticationFailed.xml(auth.failureDetail()));
        }
        return accessGate.refusal(subRequest, path,
                container -> publicAccessLevel(subRequest.accountName(), container));
    }

    private Response snapshotBlob(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeCreate(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            String key = objKey(request.accountName(), containerName, blobName);
            Optional<StoredObject> existing = store.get(key);
            if (existing.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response conditionFailure = validateBlobConditions(request, existing);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateSnapshot(request, key);
            if (leaseFailure != null) {
                return leaseFailure;
            }
            String snapshot = softDelete.nextSnapshot(key);
            StoredObject blob = existing.get();
            store.put(snapshotKey(request.accountName(), containerName, blobName, snapshot),
                    new StoredObject(blob.key(), Arrays.copyOf(blob.data(), blob.data().length),
                            new HashMap<>(blob.metadata()), blob.lastModified(), blob.etag()));
            StoredObject current = versions.enabled(request.accountName())
                    ? versions.update(request.accountName(), key, existing, blob) : blob;
            return Response.status(Response.Status.CREATED)
                    .header("x-ms-snapshot", snapshot)
                    .header("ETag", blob.etag())
                    .header(VERSION_ID_HEADER, BlobVersions.idOf(current))
                    .build();
        });
    }

    private static Response cannotNameAVersion() {
        return new AzureErrorResponse("InvalidQueryParameterValue",
                "This operation is not permitted on a blob version.")
                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    private static Response snapshotIsImmutable() {
        return new AzureErrorResponse("SnapshotsPresent",
                "This operation is not permitted on a blob snapshot.")
                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /** The blob, or the snapshot or version of it, that the request names. */
    private Optional<StoredObject> findBlob(AzureRequest request, String containerName, String blobName) {
        return findBlob(request.accountName(), containerName, blobName, request.queryParams().get("snapshot"),
                request.queryParams().get(VERSION_ID_PARAMETER));
    }

    private Optional<StoredObject> findBlob(String accountName, String containerName, String blobName,
                                            String snapshot, String versionId) {
        return snapshot == null && versionId != null
                ? versions.find(objKey(accountName, containerName, blobName), versionId)
                : store.get(blobKey(accountName, containerName, blobName, snapshot, versionId));
    }

    /** The key of the blob, or of the snapshot or version of it, that the request names. */
    private String blobKey(AzureRequest request, String containerName, String blobName) {
        return blobKey(request.accountName(), containerName, blobName, request.queryParams().get("snapshot"),
                request.queryParams().get(VERSION_ID_PARAMETER));
    }

    private String blobKey(String accountName, String containerName, String blobName, String snapshot,
                           String versionId) {
        if (snapshot != null) {
            return snapshotKey(accountName, containerName, blobName, snapshot);
        }
        String key = objKey(accountName, containerName, blobName);
        return versionId == null ? key : versions.key(key, versionId);
    }

    private Response setBlobTier(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeWrite(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        if (request.headers().getHeaderString(BlobTagQuery.IF_TAGS_HEADER) != null) {
            Response tagsAuthFailure = authorizeTags(request, containerName, blobName);
            if (tagsAuthFailure != null) {
                return tagsAuthFailure;
            }
        }
        return write(request, () -> {
            String key = blobKey(request, containerName, blobName);
            Optional<StoredObject> object = store.get(key);
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response conditionFailure = validateIfTags(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            if (key.equals(objKey(request.accountName(), containerName, blobName))) {
                Response leaseFailure = leaseService.validateWrite(request, key);
                if (leaseFailure != null) {
                    return leaseFailure;
                }
            }
            StoredObject blob = object.get();
            Map<String, String> metadata = new HashMap<>(blob.metadata());
            Response tierFailure = applyAccessTier(request, metadata, object, true);
            if (tierFailure != null) {
                return tierFailure;
            }
            store.put(key, new StoredObject(blob.key(), blob.data(), metadata, blob.lastModified(), blob.etag()));
            return Response.ok().build();
        });
    }

    private Response applyAccessTier(AzureRequest request, Map<String, String> metadata,
                                     Optional<StoredObject> existing, boolean required) {
        String tier = request.headers().getHeaderString("x-ms-access-tier");
        if (tier == null) {
            if (required) {
                return new AzureErrorResponse("MissingRequiredHeader",
                        "An HTTP header that's mandatory for this request is not specified.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            if ("BlockBlob".equalsIgnoreCase(metadata.getOrDefault("BlobType", "BlockBlob"))) {
                existing.filter(blob -> "BlockBlob".equalsIgnoreCase(
                        blob.metadata().getOrDefault("BlobType", "BlockBlob"))).ifPresent(blob -> {
                    copyIfPresent(blob.metadata(), metadata, ACCESS_TIER_KEY);
                    copyIfPresent(blob.metadata(), metadata, ACCESS_TIER_CHANGE_TIME_KEY);
                });
            }
            return null;
        }
        String canonical = switch (tier.toLowerCase(Locale.ROOT)) {
            case "hot" -> "Hot";
            case "cool" -> "Cool";
            case "cold" -> "Cold";
            case "archive" -> "Archive";
            case "smart" -> "Smart";
            default -> null;
        };
        if (canonical == null) {
            return invalidHeaderValue();
        }
        if (!"BlockBlob".equalsIgnoreCase(metadata.getOrDefault("BlobType", "BlockBlob"))) {
            return new AzureErrorResponse("AccessTierNotSupportedForBlobType",
                    "The access tier is not supported for this blob type.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if ("Archive".equals(canonical) || "Smart".equals(canonical)) {
            return notImplemented();
        }
        String oldTier = existing.map(StoredObject::metadata).map(values -> values.get(ACCESS_TIER_KEY))
                .orElse(null);
        if (canonical.equals(oldTier)) {
            existing.ifPresent(blob -> copyIfPresent(blob.metadata(), metadata, ACCESS_TIER_CHANGE_TIME_KEY));
        } else {
            metadata.put(ACCESS_TIER_CHANGE_TIME_KEY, Instant.now().toString());
        }
        metadata.put(ACCESS_TIER_KEY, canonical);
        return null;
    }

    private Response getBlobMetadata(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeRead(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        Optional<StoredObject> object = findBlob(request, containerName, blobName);
        if (object.isEmpty()) {
            return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        StoredObject so = object.get();
        Response conditionFailure = validateReadConditions(request, so);
        if (conditionFailure != null) {
            return conditionFailure;
        }

        Response.ResponseBuilder rb = Response.ok()
                .header("Last-Modified", RFC1123_DATE_TIME.format(so.lastModified()))
                .header("ETag", so.etag());
        addUserMetadataHeaders(rb, so.metadata());
        return rb.build();
    }

    private Response setBlobProperties(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeWrite(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            Optional<StoredObject> object = store.get(objKey(request.accountName(), containerName, blobName));
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            Response conditionFailure = validateBlobConditions(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateWrite(request,
                    objKey(request.accountName(), containerName, blobName));
            if (leaseFailure != null) {
                return leaseFailure;
            }

            StoredObject so = object.get();
            Map<String, String> metadata = new HashMap<>(so.metadata());
            String contentType = request.headers().getHeaderString("x-ms-blob-content-type");
            boolean setsHttpHeaders = contentType != null || BLOB_HTTP_PROPERTY_HEADERS.keySet().stream()
                    .anyMatch(header -> request.headers().getHeaderString(header) != null);
            // Azure replaces the whole set: a header left out of the request is cleared.
            if (setsHttpHeaders) {
                metadata.put("Content-Type", usableContentType(contentType));
                BLOB_HTTP_PROPERTY_HEADERS.forEach((requestHeader, property) -> {
                    String value = request.headers().getHeaderString(requestHeader);
                    if (value != null) {
                        metadata.put(property, value);
                    } else {
                        metadata.remove(property);
                    }
                });
            }

            String etag = etags.next();
            store.put(objKey(request.accountName(), containerName, blobName),
                    new StoredObject(so.key(), so.data(), metadata, Instant.now(), etag));

            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(Instant.now()))
                    .header("ETag", etag)
                    .build();
        });
    }

    private Response setBlobMetadata(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeWrite(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        return write(request, () -> {
            Optional<StoredObject> object = store.get(objKey(request.accountName(), containerName, blobName));
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }

            Response conditionFailure = validateBlobConditions(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            Response leaseFailure = leaseService.validateWrite(request,
                    objKey(request.accountName(), containerName, blobName));
            if (leaseFailure != null) {
                return leaseFailure;
            }

            StoredObject so = object.get();
            Map<String, String> metadata = new HashMap<>();
            so.metadata().forEach((key, value) -> {
                if (!key.startsWith(USER_METADATA_PREFIX)) {
                    metadata.put(key, value);
                }
            });
            metadata.putAll(readUserMetadata(request));

            String etag = etags.next();
            StoredObject written = versions.update(request.accountName(),
                    objKey(request.accountName(), containerName, blobName), object,
                    new StoredObject(so.key(), so.data(), metadata, Instant.now(), etag));

            return Response.ok()
                    .header("Last-Modified", RFC1123_DATE_TIME.format(Instant.now()))
                    .header("ETag", etag)
                    .header(VERSION_ID_HEADER, BlobVersions.idOf(written))
                    .build();
        });
    }

    // ── Blob index tags ──────────────────────────────────────────────────────

    /** GET /{container}/{blob}?comp=tags: Get Blob Tags. */
    private Response getBlobTags(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeTags(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        Optional<StoredObject> object = findBlob(request, containerName, blobName);
        if (object.isEmpty()) {
            return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        Response conditionFailure = validateTagOperationConditions(request, object);
        if (conditionFailure != null) {
            return conditionFailure;
        }
        return Response.ok(BlobTags.toXml(BlobTags.of(object.get().metadata())))
                .type(MediaType.APPLICATION_XML)
                .build();
    }

    /**
     * PUT /{container}/{blob}?comp=tags: Set Blob Tags. Replaces the whole tag set and, unlike
     * every other write, leaves the blob's ETag and Last-Modified untouched.
     */
    private Response setBlobTags(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeTags(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        Map<String, String> tags;
        try {
            tags = BlobTags.fromXml(new String(
                    StorageControlBody.read(request, StorageControlBody.TAGS_LIMIT), StandardCharsets.UTF_8));
        } catch (StorageControlBody.TooLargeException e) {
            return BlobTags.tagsTooLarge().toResponse();
        } catch (BlobTagException e) {
            return e.toResponse();
        } catch (IOException e) {
            LOGGER.errorf(e, "setBlobTags I/O error: container=%s blob=%s", containerName, blobName);
            return Response.serverError().build();
        }
        return write(request, () -> {
            String key = blobKey(request, containerName, blobName);
            Optional<StoredObject> object = store.get(key);
            if (object.isEmpty()) {
                return new AzureErrorResponse("BlobNotFound", "The specified blob does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response conditionFailure = validateTagOperationConditions(request, object);
            if (conditionFailure != null) {
                return conditionFailure;
            }
            if (key.equals(objKey(request.accountName(), containerName, blobName))) {
                Response leaseFailure = leaseService.validateWrite(request, key);
                if (leaseFailure != null) {
                    return leaseFailure;
                }
            }
            StoredObject so = object.get();
            Map<String, String> metadata = new HashMap<>(so.metadata());
            BlobTags.store(metadata, tags);
            store.put(key, new StoredObject(so.key(), so.data(), metadata, so.lastModified(), so.etag()));
            return Response.noContent().build();
        });
    }

    /**
     * Get and Set Blob Tags take their ETag conditions as {@code x-ms-blob-if-match} and
     * {@code x-ms-blob-if-none-match}, not the standard headers, plus {@code x-ms-if-tags}.
     */
    private static Response validateTagOperationConditions(AzureRequest request, Optional<StoredObject> object) {
        String etag = object.map(StoredObject::etag).orElse(null);
        String ifMatch = request.headers().getHeaderString("x-ms-blob-if-match");
        String ifNoneMatch = request.headers().getHeaderString("x-ms-blob-if-none-match");
        if ((ifMatch != null && (etag == null || !etagMatches(ifMatch, etag)))
                || (ifNoneMatch != null && etag != null && etagMatches(ifNoneMatch, etag))) {
            return new AzureErrorResponse("ConditionNotMet",
                    "The condition specified using HTTP conditional header(s) is not met.")
                    .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
        }
        return validateIfTags(request, object);
    }

    /**
     * Find Blobs by Tags: {@code GET /?comp=blobs} across the account, or
     * {@code GET /{container}?restype=container&comp=blobs} within one container. Each result
     * carries the blob's values for the tags the expression names. Snapshots are not indexed.
     */
    private Response findBlobsByTags(AzureRequest request, String containerName) {
        Response authFailure = authorizeFilter(request, containerName);
        if (authFailure != null) {
            return authFailure;
        }
        if (containerName != null && store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
            return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        String where = request.queryParams().get("where");
        String marker = request.queryParams().getOrDefault("marker", "");
        int maxResults;
        BlobTagQuery query;
        try {
            maxResults = parseFilterMaxResults(request.queryParams().get("maxresults"));
            query = where == null ? null : BlobTagQuery.where(where);
        } catch (BlobTagException e) {
            return e.toResponse();
        }

        String accountPrefix = request.accountName() + "/";
        String keyPrefix = containerName == null ? accountPrefix : accountPrefix + containerName + "/";
        String lowerBound = decodeFilterMarker(marker);
        List<TaggedBlob> matches = new ArrayList<>();
        if (query != null) {
            for (String key : store.keys()) {
                if (!key.startsWith(keyPrefix)) {
                    continue;
                }
                Optional<StoredObject> object = store.get(key);
                if (object.isEmpty()) {
                    continue;
                }
                int separator = key.indexOf('/', accountPrefix.length());
                if (separator < 0) {
                    continue;
                }
                TaggedBlob candidate = new TaggedBlob(key.substring(accountPrefix.length(), separator),
                        key.substring(separator + 1), BlobTags.of(object.get().metadata()));
                if (candidate.position().compareTo(lowerBound) >= 0
                        && query.matches(candidate.tags(), candidate.container())) {
                    matches.add(new TaggedBlob(candidate.container(), candidate.name(),
                            query.matchedTags(candidate.tags())));
                }
            }
        }
        matches.sort(Comparator.comparing(TaggedBlob::position));

        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .startAttr("EnumerationResults", "ServiceEndpoint", "http://localhost:4577/" + request.accountName())
                .elem("Where", where == null ? "" : where)
                .start("Blobs");
        for (TaggedBlob blob : matches.subList(0, Math.min(maxResults, matches.size()))) {
            xml.start("Blob")
                    .elem("Name", blob.name())
                    .elem("ContainerName", blob.container())
                    .start("Tags");
            BlobTags.appendTagSet(xml, blob.tags());
            xml.end("Tags").end("Blob");
        }
        xml.end("Blobs");
        if (matches.size() > maxResults) {
            TaggedBlob next = matches.get(maxResults);
            xml.elem("NextMarker", encodeFilterMarker(next.position()));
        } else {
            xml.selfClose("NextMarker");
        }
        return Response.ok(xml.end("EnumerationResults").build()).type(MediaType.APPLICATION_XML).build();
    }

    private record TaggedBlob(String container, String name, Map<String, String> tags) {
        /**
         * Sort and continuation key: container, then blob name. NUL sorts below every character a
         * container name may hold, so the order is by container first.
         */
        String position() {
            return container + '\u0000' + name;
        }
    }

    /** Find Blobs by Tags answers at most 5000 results per page, the List Blobs ceiling. */
    private static int parseFilterMaxResults(String value) {
        if (value == null || value.isBlank()) {
            return 5000;
        }
        try {
            int maxResults = Integer.parseInt(value.trim());
            if (maxResults < 1) {
                throw new BlobTagException(400, "OutOfRangeQueryParameterValue",
                        "One of the query parameters specified in the request URI is outside the permissible range.",
                        Map.of("QueryParameterName", "maxresults", "QueryParameterValue", value));
            }
            return Math.min(maxResults, 5000);
        } catch (NumberFormatException e) {
            throw new BlobTagException(400, "InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.",
                    Map.of("QueryParameterName", "maxresults", "QueryParameterValue", value));
        }
    }

    /** The continuation is opaque to clients; it names the first container/blob of the next page. */
    private static String encodeFilterMarker(String position) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(position.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeFilterMarker(String marker) {
        if (marker.isEmpty()) {
            return "";
        }
        try {
            return new String(Base64.getUrlDecoder().decode(marker), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            LOGGER.debugv("Ignoring an unreadable Find Blobs by Tags marker: {0}", marker);
            return "";
        }
    }

    /** Put Blob and Put Block List: replace the blob's tags with {@code x-ms-tags}, if sent. */
    private static Response applyRequestTags(AzureRequest request, Map<String, String> metadata) {
        try {
            BlobTags.store(metadata, BlobTags.fromHeader(request.headers().getHeaderString(BlobTags.HEADER)));
            return null;
        } catch (BlobTagException e) {
            return e.toResponse();
        }
    }

    private Response listBlobs(AzureRequest request, String containerName) {
        Response authFailure = authorizeList(request, containerName);
        if (authFailure != null) {
            return authFailure;
        }
        String prefix = request.queryParams().getOrDefault("prefix", "");
        String delimiter = request.queryParams().getOrDefault("delimiter", "");
        String marker = request.queryParams().getOrDefault("marker", "");
        String startFrom = request.queryParams().getOrDefault("startFrom", "");
        int maxResults = parseMaxResults(request.queryParams().get("maxresults"));
        boolean includeMetadata = includes(request, "metadata");
        boolean includeSnapshots = includes(request, "snapshots");
        boolean includeVersions = includes(request, "versions");
        boolean includeDeleted = includes(request, "deleted");
        String apiVersion = request.headers().getHeaderString("x-ms-version");
        if (includeSnapshots && !delimiter.isEmpty()
                && apiVersion != null && apiVersion.compareTo("2021-06-08") < 0) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Snapshots cannot be listed with a delimiter in service versions prior to 2021-06-08.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        List<BlobModels.BlobItem> blobs = new ArrayList<>();
        scanBlobs(request.accountName(), containerName, prefix).forEach(so -> blobs.add(
                toBlobItem(request.accountName(), null, BlobVersions.idOf(so), true, null, so, includeMetadata)));
        if (includeVersions) {
            versions.previous(objKey(request.accountName(), containerName, prefix)).forEach(so -> blobs.add(
                    toBlobItem(request.accountName(), null, BlobVersions.idOf(so), false, null, so, includeMetadata)));
        }
        if (includeSnapshots) {
            String snapKeyPrefix = SNAPSHOT_PREFIX + objKey(request.accountName(), containerName, prefix);
            for (String storeKey : store.keys()) {
                if (!storeKey.startsWith(snapKeyPrefix)) {
                    continue;
                }
                Optional<StoredObject> stored = store.get(storeKey);
                if (stored.isEmpty()) {
                    continue;
                }
                StoredObject so = stored.get();
                String expectedPrefix = snapshotPrefix(request.accountName(), containerName, blobNameOf(so));
                if (storeKey.startsWith(expectedPrefix)) {
                    blobs.add(toBlobItem(request.accountName(), storeKey.substring(expectedPrefix.length()), null,
                            false, null, so, includeMetadata));
                }
            }
        }
        if (includeDeleted) {
            leaseService.exclusively(softDelete::dropExpired);
            softDelete.in(objKey(request.accountName(), containerName, "")).stream()
                    .filter(deleted -> blobNameOf(deleted.blob()).startsWith(prefix))
                    .filter(deleted -> includeSnapshots || deleted.snapshot() == null)
                    .filter(deleted -> includeVersions || deleted.versionId() == null)
                    .forEach(deleted -> blobs.add(toBlobItem(request.accountName(), deleted.snapshot(),
                            deleted.versionId(), false, deleted, deleted.blob(), includeMetadata)));
        }
        List<Object> items = new ArrayList<>(blobs.size());
        Set<String> seenPrefixes = new HashSet<>();
        for (BlobModels.BlobItem blob : blobs) {
            int delimiterIndex = delimiter.isEmpty() ? -1 : blob.Name().indexOf(delimiter, prefix.length());
            if (delimiterIndex < 0) {
                items.add(blob);
                continue;
            }
            String blobPrefix = blob.Name().substring(0, delimiterIndex + delimiter.length());
            if (seenPrefixes.add(blobPrefix)) {
                items.add(new BlobModels.BlobPrefix(blobPrefix));
            }
        }
        items.sort(BlobServiceHandler::compareListItems);

        int start = findListStart(items, marker, startFrom, includeSnapshots || includeVersions);
        int end = Math.min(start + maxResults, items.size());
        String nextMarker = end < items.size() ? encodeNextMarker(items, end, includeSnapshots || includeVersions) : "";

        XmlBuilder xml = new XmlBuilder()
                .startAttr("EnumerationResults",
                        "ServiceEndpoint", "http://localhost:4577/" + request.accountName(),
                        "ContainerName", containerName)
                .elem("Prefix", prefix);
        if (!delimiter.isEmpty()) {
            xml.elem("Delimiter", delimiter);
        }
        xml.elem("Marker", marker)
                .elem("MaxResults", maxResults)
                .start("Blobs");
        for (Object item : items.subList(start, end)) {
            if (item instanceof BlobModels.BlobPrefix blobPrefix) {
                xml.start("BlobPrefix")
                        .elem("Name", blobPrefix.Name())
                        .end("BlobPrefix");
            } else if (item instanceof BlobModels.BlobItem blob) {
                appendBlobListItem(xml, blob);
            }
        }
        String response = xml.end("Blobs")
                .elem("NextMarker", nextMarker)
                .end("EnumerationResults")
                .build();

        return Response.ok(response).type(MediaType.APPLICATION_XML).build();
    }

    private static String blobNameOf(StoredObject blob) {
        return blob.metadata().getOrDefault("Name", blob.key());
    }

    private BlobModels.BlobItem toBlobItem(String accountName, String snapshot, String versionId, boolean current,
                                           BlobSoftDelete.Deleted deleted, StoredObject so, boolean includeMetadata) {
        String blobType = so.metadata().getOrDefault("BlobType", "BlockBlob");
        boolean blockBlob = "BlockBlob".equalsIgnoreCase(blobType);
        return new BlobModels.BlobItem(blobNameOf(so), snapshot, versionId, current && versionId != null ? true : null,
                deleted != null ? true : null,
                new BlobModels.BlobProperties(
                RFC1123_DATE_TIME.format(so.lastModified()),
                unquote(so.etag()),
                (long) so.data().length,
                usableContentType(so.metadata().get("Content-Type")),
                blobType,
                blockBlob ? so.metadata().getOrDefault(ACCESS_TIER_KEY, accountAccessTier(accountName)) : null,
                blockBlob && !so.metadata().containsKey(ACCESS_TIER_KEY) ? true : null,
                so.metadata().containsKey(ACCESS_TIER_CHANGE_TIME_KEY)
                        ? RFC1123_DATE_TIME.format(Instant.parse(so.metadata().get(ACCESS_TIER_CHANGE_TIME_KEY)))
                        : null,
                deleted != null ? RFC1123_DATE_TIME.format(deleted.time()) : null,
                deleted != null ? deleted.remainingDays() : null
        ), includeMetadata ? userMetadata(so.metadata()) : null);
    }

    private static String listItemName(Object item) {
        return item instanceof BlobModels.BlobPrefix blobPrefix
                ? blobPrefix.Name()
                : ((BlobModels.BlobItem) item).Name();
    }

    private static int compareListItems(Object a, Object b) {
        int nameCmp = listItemName(a).compareTo(listItemName(b));
        if (nameCmp != 0) {
            return nameCmp;
        }
        if (a instanceof BlobModels.BlobItem blobA && b instanceof BlobModels.BlobItem blobB) {
            return comparePositions(positionOf(blobA), positionOf(blobB));
        }
        return Boolean.compare(a instanceof BlobModels.BlobItem, b instanceof BlobModels.BlobItem);
    }

    /** Where a snapshot or previous version stands among the entries of its blob; null for the blob itself, the last. */
    private static String positionOf(BlobModels.BlobItem blob) {
        if (blob.Snapshot() != null) {
            return blob.Snapshot();
        }
        return blob.IsCurrentVersion() == null ? blob.VersionId() : null;
    }

    /** By time; a snapshot and a version of one instant write it with different digits, so they are never equal. */
    static int comparePositions(String a, String b) {
        if (Objects.equals(a, b)) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        try {
            int byTime = Instant.parse(a).compareTo(Instant.parse(b));
            return byTime != 0 ? byTime : a.compareTo(b);
        } catch (DateTimeException ignored) {
            // Fall back to lexical order for non-ISO snapshot ids loaded from storage.
            return a.compareTo(b);
        }
    }

    private static int findListStart(List<Object> items, String marker, String startFrom, boolean severalPerName) {
        String markerName = marker;
        String markerPosition = null;
        boolean hasPosition = false;
        if (severalPerName && marker.startsWith("2!")) {
            try {
                String decoded = new String(Base64.getDecoder().decode(marker.substring(2)), StandardCharsets.UTF_8);
                int sep = decoded.indexOf('\0');
                if (sep >= 0) {
                    markerName = decoded.substring(0, sep);
                    markerPosition = sep + 1 == decoded.length() ? null : decoded.substring(sep + 1);
                    hasPosition = true;
                }
            } catch (IllegalArgumentException ignored) {
                // Not an encoded position; treat as a plain blob name marker.
            }
        }
        int start = 0;
        while (start < items.size()) {
            Object item = items.get(start);
            String name = listItemName(item);
            if (!startFrom.isEmpty() && name.compareTo(startFrom) < 0) {
                start++;
                continue;
            }
            if (!markerName.isEmpty()) {
                int nameCmp = name.compareTo(markerName);
                if (nameCmp < 0 || (nameCmp == 0 && hasPosition
                        && (item instanceof BlobModels.BlobItem blob
                                ? comparePositions(positionOf(blob), markerPosition) < 0
                                : markerPosition != null))) {
                    start++;
                    continue;
                }
            }
            break;
        }
        return start;
    }

    private static String encodeNextMarker(List<Object> items, int nextIndex, boolean severalPerName) {
        Object next = items.get(nextIndex);
        if (severalPerName) {
            String name = listItemName(next);
            String position = next instanceof BlobModels.BlobItem blob ? positionOf(blob) : null;
            boolean sameNameAsPrevious = nextIndex > 0 && listItemName(items.get(nextIndex - 1)).equals(name);
            if (position != null || sameNameAsPrevious || name.startsWith("2!")) {
                String raw = name + "\0" + (position == null ? "" : position);
                return "2!" + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
            }
        }
        return listItemName(next);
    }

    private static void appendBlobListItem(XmlBuilder xml, BlobModels.BlobItem blob) {
        BlobModels.BlobProperties properties = blob.Properties();
        xml.start("Blob")
                .elem("Name", blob.Name())
                .elem("Snapshot", blob.Snapshot())
                .elem("VersionId", blob.VersionId())
                .elem("IsCurrentVersion", blob.IsCurrentVersion() == null ? null : blob.IsCurrentVersion().toString())
                .elem("Deleted", blob.Deleted() == null ? null : blob.Deleted().toString())
                .start("Properties")
                .elem("Last-Modified", properties.LastModified())
                .elem("Etag", properties.Etag())
                .elem("Content-Length", properties.ContentLength())
                .elem("Content-Type", properties.ContentType())
                .elem("BlobType", properties.BlobType())
                .elem("AccessTier", properties.AccessTier())
                .elem("AccessTierInferred", properties.AccessTierInferred() == null
                        ? null : properties.AccessTierInferred().toString())
                .elem("AccessTierChangeTime", properties.AccessTierChangeTime())
                .elem("DeletedTime", properties.DeletedTime())
                .elem("RemainingRetentionDays", properties.RemainingRetentionDays() == null
                        ? null : properties.RemainingRetentionDays().toString())
                .end("Properties");
        if (blob.Metadata() != null && !blob.Metadata().isEmpty()) {
            xml.start("Metadata");
            blob.Metadata().forEach(xml::elem);
            xml.end("Metadata");
        }
        xml.end("Blob");
    }

    private Response listDataLakePaths(AzureRequest request, String filesystem) {
        String directory = request.queryParams().get("directory");
        Response authFailure = authorizeList(request, filesystem, directory);
        if (authFailure != null) {
            return authFailure;
        }
        if (store.get(nsKey(request.accountName(), filesystem)).isEmpty()) {
            return new AzureErrorResponse("FilesystemNotFound", "The specified filesystem does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (directory != null && !directory.isEmpty()
                && !dataLakePathOperations.pathExists(request.accountName(), filesystem, directory)) {
            return new AzureErrorResponse("PathNotFound", "The specified path does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        boolean recursive = Boolean.parseBoolean(request.queryParams().getOrDefault("recursive", "false"));
        List<DataLakePathListResponse.PathEntry> entries =
                dataLakePathOperations.list(request.accountName(), filesystem, directory, recursive);
        DataLakeContinuation continuation = parseDataLakeContinuation(
                request.queryParams().get("continuation"));
        if (!continuation.valid()) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "Value for one of the query parameters specified in the request URI is invalid.")
                    .toDataLakeJsonResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        int start = continuation.startFrom() == null
                ? continuation.offset()
                : findDataLakeStartIndex(entries, directory, continuation.startFrom());
        int maxResults = parseDataLakeMaxResults(request.queryParams().get("maxResults"));
        int end = Math.min(start + maxResults, entries.size());
        List<DataLakePathListResponse.PathEntry> page = start >= entries.size()
                ? List.of()
                : entries.subList(start, end);

        Response.ResponseBuilder builder = Response.ok(new DataLakePathListResponse(page))
                .type(MediaType.APPLICATION_JSON_TYPE);
        if (end < entries.size()) {
            builder.header("x-ms-continuation", Integer.toString(end));
        }
        return builder.build();
    }

    private static int parseMaxResults(String value) {
        if (value == null || value.isBlank()) {
            return 1000;
        }
        return Integer.parseInt(value);
    }

    private static int parseDataLakeMaxResults(String value) {
        if (value == null || value.isBlank()) {
            return 5000;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 1) {
                return 5000;
            }
            return Math.min(parsed, 5000);
        } catch (NumberFormatException e) {
            return 5000;
        }
    }

    /**
     * Parse either Floci's server-generated numeric page offset or the HNS
     * startFrom continuation token generated by Hadoop ABFS 3.3.4. Hadoop's
     * XNS token is Base64("<crc64> 0 <entryName>"). We intentionally do not
     * validate Hadoop's CRC: Azure treats the token as opaque and the emulator
     * only needs the observable lexical startFrom behavior.
     */
    private static DataLakeContinuation parseDataLakeContinuation(String value) {
        if (value == null || value.isBlank()) {
            return new DataLakeContinuation(0, null, true);
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed < 0
                    ? new DataLakeContinuation(0, null, false)
                    : new DataLakeContinuation(parsed, null, true);
        } catch (NumberFormatException ignored) {
            // Hadoop HNS startFrom token is opaque Base64 rather than an integer.
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
            int firstSpace = decoded.indexOf(' ');
            int secondSpace = firstSpace < 0 ? -1 : decoded.indexOf(' ', firstSpace + 1);
            if (firstSpace <= 0 || secondSpace <= firstSpace + 1 || secondSpace == decoded.length() - 1) {
                return new DataLakeContinuation(0, null, false);
            }
            String marker = decoded.substring(firstSpace + 1, secondSpace);
            if (!"0".equals(marker)) {
                return new DataLakeContinuation(0, null, false);
            }
            String startFrom = decoded.substring(secondSpace + 1);
            if (startFrom.isBlank() || startFrom.startsWith("/")) {
                return new DataLakeContinuation(0, null, false);
            }
            return new DataLakeContinuation(0, startFrom, true);
        } catch (IllegalArgumentException e) {
            return new DataLakeContinuation(0, null, false);
        }
    }

    private static int findDataLakeStartIndex(
            List<DataLakePathListResponse.PathEntry> entries,
            String directory,
            String startFrom) {
        String normalizedDirectory = normalizeDataLakePath(directory);
        for (int index = 0; index < entries.size(); index++) {
            String name = entries.get(index).name();
            String relative = name;
            if (normalizedDirectory != null && !normalizedDirectory.isBlank()) {
                String prefix = normalizedDirectory + "/";
                if (name.startsWith(prefix)) {
                    relative = name.substring(prefix.length());
                }
            }
            if (relative.compareTo(startFrom) >= 0) {
                return index;
            }
        }
        return entries.size();
    }

    private record DataLakeContinuation(int offset, String startFrom, boolean valid) {
    }

    // ── Block Blob ────────────────────────────────────────────────────────────

    /**
     * PUT /{container}/{blob}?comp=block&blockid={BASE64}
     * <p>Stages one block. Data is stored under a {@code __blk__:} key and only
     * becomes part of the blob after a successful {@link #putBlockList}.
     */
    private Response putBlock(AzureRequest request, String containerName, String blobName) {
        try {
            Response authFailure = authorizeWrite(request, containerName, blobName);
            if (authFailure != null) {
                return authFailure;
            }
            String blockId = request.queryParams().get("blockid");
            if (blockId == null || blockId.isBlank()) {
                return invalidBlockId();
            }
            return stageBlock(request, containerName, blobName, blockId, request.bodyStream().readAllBytes());
        } catch (IOException e) {
            LOGGER.errorf(e, "putBlock I/O error: container=%s blob=%s", containerName, blobName);
            return Response.serverError().build();
        }
    }

    /**
     * PUT /{container}/{blob}?comp=block&blockid={BASE64} with {@code x-ms-copy-source}: Put Block From URL
     * ({@code BlockBlob_StageBlockFromURL}). Stages the source's bytes, or the {@code x-ms-source-range} of them,
     * the way {@link #putBlock} stages a body. The request carries no body of its own.
     */
    private Response putBlockFromUrl(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeWrite(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        if (hasBody(request)) {
            return invalidHeaderValue();
        }
        String blockId = request.queryParams().get("blockid");
        if (blockId == null || blockId.isBlank()) {
            return invalidBlockId();
        }
        String sourceRangeHeader = request.headers().getHeaderString("x-ms-source-range");
        Optional<SourceRange> sourceRange = SourceRange.parse(sourceRangeHeader);
        if (sourceRangeHeader != null && sourceRange.isEmpty()) {
            return invalidHeaderValue();
        }
        return write(request, () -> {
            if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            CopySourceRead read = readCopySource(request, true);
            if (read.failure() != null) {
                return read.failure();
            }
            byte[] source = read.source().data();
            byte[] data;
            if (sourceRange.isPresent()) {
                // A range starting past the end fails the source read with 416, as a ranged Get Blob does.
                if (sourceRange.get().start() >= source.length) {
                    return cannotVerifyCopySource(416,
                            "The range specified is invalid for the current size of the resource.");
                }
                data = sourceRange.get().of(source);
            } else {
                data = Arrays.copyOf(source, source.length);
            }
            String contentMd5 = md5Base64(data);
            Response md5Failure = validateMd5(request.headers().getHeaderString("x-ms-source-content-md5"), contentMd5);
            if (md5Failure != null) {
                return md5Failure;
            }
            Response staged = stageBlock(request, containerName, blobName, blockId, data);
            return staged.getStatus() == Response.Status.CREATED.getStatusCode()
                    ? Response.fromResponse(staged).header("Content-MD5", contentMd5).build()
                    : staged;
        });
    }

    /**
     * Stages {@code data} as block {@code blockId} of the blob, after the container, lease and customer-provided
     * key checks that Put Block and Put Block From URL share.
     */
    private Response stageBlock(AzureRequest request, String containerName, String blobName, String blockId,
                                byte[] data) {
        return write(request, () -> {
            if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            Response leaseFailure = leaseService.validateWrite(request,
                    objKey(request.accountName(), containerName, blobName));
            if (leaseFailure != null) {
                return leaseFailure;
            }
            String customerProvidedKey = request.headers().getHeaderString("x-ms-encryption-key");
            String customerProvidedKeySha256 =
                    request.headers().getHeaderString("x-ms-encryption-key-sha256");
            String calculatedKeySha256 = customerProvidedKey == null
                    ? null
                    : customerProvidedKeySha256(customerProvidedKey);
            if (customerProvidedKey != null
                    && (calculatedKeySha256 == null || !calculatedKeySha256.equals(customerProvidedKeySha256))) {
                return new AzureErrorResponse("InvalidHeaderValue",
                        "The value for one of the HTTP headers is not in the correct format.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            List<StoredObject> stagedBlocks = store.scan(key -> key.startsWith(
                    blockStagingPrefix(request.accountName(), containerName, blobName)));
            if (!stagedBlocks.isEmpty()) {
                String stagedCustomerProvidedKeySha256 =
                        stagedBlocks.getFirst().metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
                if (stagedCustomerProvidedKeySha256 == null && customerProvidedKey != null) {
                    return new AzureErrorResponse("BlobDoesNotUseCustomerSpecifiedEncryption",
                            "The blob does not use customer specified encryption, but customer specified encryption was provided in the request.")
                            .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }
                if (stagedCustomerProvidedKeySha256 != null && customerProvidedKey == null) {
                    return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                            "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                            .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }
                if (stagedCustomerProvidedKeySha256 != null
                        && !stagedCustomerProvidedKeySha256.equals(customerProvidedKeySha256)) {
                    return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                            "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                            .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }
            }
            Map<String, String> metadata = new HashMap<>();
            metadata.put("BlockId", blockId);
            if (customerProvidedKey != null) {
                metadata.put(CUSTOMER_PROVIDED_KEY_SHA256, customerProvidedKeySha256);
            }
            store.put(blockStagingKey(request.accountName(), containerName, blobName, blockId),
                    new StoredObject(blockId, data, metadata, Instant.now(),
                            etags.next()));
            return Response.status(Response.Status.CREATED)
                    .header("x-ms-request-server-encrypted", "true")
                    .header("Content-Length", 0)
                    .build();
        });
    }

    private static Response invalidBlockId() {
        return new AzureErrorResponse("InvalidQueryParameterValue",
                "Value for one of the query parameters specified in the request URI is invalid.")
                .toXmlResponse(400);
    }

    /**
     * True when a request that must carry no body declares one. Put Blob From URL and Put Block From URL take
     * their content from the source; Azurite answers a non-zero {@code Content-Length} on them with
     * {@code InvalidHeaderValue}.
     */
    private static boolean hasBody(AzureRequest request) {
        String contentLength = request.headers().getHeaderString(HttpHeaders.CONTENT_LENGTH);
        return contentLength != null && !"0".equals(contentLength.trim());
    }

    /** {@code null} when no MD5 was supplied or it matches; {@code 400 Md5Mismatch} otherwise. */
    private static Response validateMd5(String expectedBase64, String actualBase64) {
        if (expectedBase64 == null || expectedBase64.equals(actualBase64)) {
            return null;
        }
        return new AzureErrorResponse("Md5Mismatch",
                "The MD5 value specified in the request did not match with the MD5 value calculated by the server.")
                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    private static String md5Base64(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is a required JDK algorithm", e);
        }
    }

    /**
     * An {@code x-ms-source-range} of a copy: {@code bytes=<start>-<end>}, both inclusive, or {@code bytes=<start>-}
     * for the rest of the source. An end before the start does not parse.
     */
    private record SourceRange(long start, Long end) {
        private static final Pattern FORMAT = Pattern.compile("bytes=(\\d+)-(\\d*)");

        static Optional<SourceRange> parse(String header) {
            if (header == null) {
                return Optional.empty();
            }
            Matcher matcher = FORMAT.matcher(header.trim());
            if (!matcher.matches()) {
                return Optional.empty();
            }
            try {
                long start = Long.parseLong(matcher.group(1));
                Long end = matcher.group(2).isEmpty() ? null : Long.parseLong(matcher.group(2));
                return end != null && end < start ? Optional.empty() : Optional.of(new SourceRange(start, end));
            } catch (NumberFormatException e) {
                // Digits too long for a long are not a valid offset.
                return Optional.empty();
            }
        }

        /** The range of {@code source}, clamped to its end; {@code start} must be within it. */
        byte[] of(byte[] source) {
            long last = end == null ? source.length - 1L : Math.min(end, source.length - 1L);
            return Arrays.copyOfRange(source, (int) start, (int) last + 1);
        }
    }

    /**
     * PUT /{container}/{blob}?comp=blocklist
     * <p>Commits an ordered list of blocks into a blob. Each entry names the list Azure searches:
     * {@code Uncommitted} the staged blocks, {@code Committed} the blob's current committed block
     * list, and {@code Latest} the staged blocks first, then the committed list. Resolving
     * {@code Latest} against the committed list is what lets a client retry a commit whose first
     * attempt already succeeded, as the Azure SDK does after a timeout.
     * After a successful commit, all staged blocks for this blob are deleted.
     */
    private Response putBlockList(AzureRequest request, String containerName, String blobName) {
        try {
            Response authFailure = authorizeWrite(request, containerName, blobName);
            if (authFailure != null) {
                return authFailure;
            }
            List<BlockListEntry> entries = parseBlockList(
                    StorageControlBody.read(request, StorageControlBody.BLOCK_LIST_LIMIT));
            if (entries.size() > MAX_COMMITTED_BLOCKS) {
                return new AzureErrorResponse("BlockListTooLong",
                        "The block list may not contain more than 50,000 blocks.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }

            return write(request, () -> {
                if (store.get(nsKey(request.accountName(), containerName)).isEmpty()) {
                    return new AzureErrorResponse("ContainerNotFound", "The specified container does not exist.")
                            .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
                }

                // Resolve every entry → block data, from the staged blocks or the committed list
                List<byte[]> chunks = new ArrayList<>(entries.size());
                List<String> committedMeta = new ArrayList<>(entries.size()); // "base64id:size"
                Optional<StoredObject> existing = store.get(
                        objKey(request.accountName(), containerName, blobName));
                // The commit is the write, so it takes Put Blob's destination checks: the conditions, the lease,
                // then 409 BlobAlreadyExists for a create-only (If-None-Match: *) commit over an existing blob.
                String blobType = requestedBlobType(request);
                Response destinationFailure =
                        validateBlobDestination(request, containerName, blobName, existing, blobType);
                if (destinationFailure != null) {
                    return destinationFailure;
                }
                Map<String, int[]> committedRanges = committedBlockRanges(existing);
                String existingCustomerProvidedKeySha256 = existing.map(StoredObject::metadata)
                        .map(metadata -> metadata.get(CUSTOMER_PROVIDED_KEY_SHA256))
                        .orElse(null);
                String stagedCustomerProvidedKeySha256 = null;
                boolean stagedEncryptionStateSet = false;

                for (BlockListEntry entry : entries) {
                    String blockId = entry.blockId();
                    byte[] blockData = null;
                    String blockCustomerProvidedKeySha256 = null;
                    if (!"Committed".equals(entry.list())) {
                        Optional<StoredObject> staged = store.get(
                                blockStagingKey(request.accountName(), containerName, blobName, blockId));
                        if (staged.isPresent()) {
                            blockData = staged.get().data();
                            blockCustomerProvidedKeySha256 =
                                    staged.get().metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
                        }
                    }
                    if (blockData == null && !"Uncommitted".equals(entry.list())) {
                        int[] range = committedRanges.get(blockId);
                        if (range != null) {
                            blockData = Arrays.copyOfRange(existing.get().data(), range[0], range[0] + range[1]);
                            blockCustomerProvidedKeySha256 = existingCustomerProvidedKeySha256;
                        }
                    }
                    if (blockData == null) {
                        return new AzureErrorResponse("InvalidBlockList",
                                "The specified block list is invalid.")
                                .toXmlResponse(400);
                    }
                    chunks.add(blockData);
                    committedMeta.add(blockId + ":" + blockData.length);
                    if (!stagedEncryptionStateSet) {
                        stagedCustomerProvidedKeySha256 = blockCustomerProvidedKeySha256;
                        stagedEncryptionStateSet = true;
                    } else if ((stagedCustomerProvidedKeySha256 == null) !=
                            (blockCustomerProvidedKeySha256 == null)
                            || (stagedCustomerProvidedKeySha256 != null
                            && !stagedCustomerProvidedKeySha256.equals(blockCustomerProvidedKeySha256))) {
                        return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                                "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                                .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                    }
                }

                String expectedCustomerProvidedKeySha256 = stagedCustomerProvidedKeySha256 != null
                        ? stagedCustomerProvidedKeySha256
                        : existing.map(StoredObject::metadata)
                                .map(metadata -> metadata.get(CUSTOMER_PROVIDED_KEY_SHA256))
                                .orElse(null);
                String customerProvidedKey = request.headers().getHeaderString("x-ms-encryption-key");
                if (expectedCustomerProvidedKeySha256 != null) {
                    if (customerProvidedKey == null) {
                        return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                                "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                                .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                    }
                    String requestKeySha256 = request.headers().getHeaderString("x-ms-encryption-key-sha256");
                    String calculatedKeySha256 = customerProvidedKeySha256(customerProvidedKey);
                    if (calculatedKeySha256 == null || !calculatedKeySha256.equals(requestKeySha256)) {
                        return new AzureErrorResponse("InvalidHeaderValue",
                                "The value for one of the HTTP headers is not in the correct format.")
                                .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
                    }
                    if (!expectedCustomerProvidedKeySha256.equals(requestKeySha256)) {
                        return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                                "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                                .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                    }
                } else if (customerProvidedKey != null) {
                    return new AzureErrorResponse("BlobDoesNotUseCustomerSpecifiedEncryption",
                            "The blob does not use customer specified encryption, but customer specified encryption was provided in the request.")
                            .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
                }

                // Concatenate all block data into the final blob body
                int totalSize = chunks.stream().mapToInt(c -> c.length).sum();
                byte[] assembled = new byte[totalSize];
                int offset = 0;
                for (byte[] chunk : chunks) {
                    System.arraycopy(chunk, 0, assembled, offset, chunk.length);
                    offset += chunk.length;
                }

                // Build blob metadata
                Map<String, String> metadata = new HashMap<>();
                metadata.put("BlobType", blobType);
                Response tierFailure = applyAccessTier(request, metadata, existing, false);
                if (tierFailure != null) {
                    return tierFailure;
                }
                addBlobHttpProperties(request, metadata, false);
                metadata.put("Name", blobName);
                metadata.put(CREATION_TIME_KEY, createdOn(existing).toString());
                // Persist committed block list for future GetBlockList calls
                metadata.put("CommittedBlocks", String.join("|", committedMeta));
                metadata.putAll(readUserMetadata(request));
                Response tagFailure = applyRequestTags(request, metadata);
                if (tagFailure != null) {
                    return tagFailure;
                }
                if (expectedCustomerProvidedKeySha256 != null) {
                    metadata.put(CUSTOMER_PROVIDED_KEY_SHA256, expectedCustomerProvidedKeySha256);
                }

                String etag = etags.next();

                // Store the blob and drop all staged blocks for this blob in one write, so a
                // write-through backend rewrites its file once per commit, not once per block.
                String stagePrefix = blockStagingPrefix(request.accountName(), containerName, blobName);
                Set<String> stagedKeys = new HashSet<>(store.keys().stream()
                        .filter(k -> k.startsWith(stagePrefix))
                        .toList());
                StoredObject written = versions.write(request.accountName(),
                        objKey(request.accountName(), containerName, blobName), existing,
                        new StoredObject(blobName, assembled, metadata, Instant.now(), etag), stagedKeys);

                return Response.status(Response.Status.CREATED)
                        .header("Last-Modified", RFC1123_DATE_TIME.format(Instant.now()))
                        .header("ETag", etag)
                        .header(VERSION_ID_HEADER, BlobVersions.idOf(written))
                        .header("x-ms-request-server-encrypted", "true")
                        .header("Content-Length", 0)
                        .build();
            });
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (IOException e) {
            LOGGER.errorf(e, "putBlockList I/O error: container=%s blob=%s", containerName, blobName);
            return Response.serverError().build();
        }
    }

    /**
     * @param bodyIsBlob whether the request body is the blob itself (Put Blob), so its Content-Type
     *     is the blob's when x-ms-blob-content-type is absent. A Put Block List body is the block
     *     list XML, so there only x-ms-blob-content-type counts.
     */
    private static void addBlobHttpProperties(AzureRequest request, Map<String, String> metadata, boolean bodyIsBlob) {
        String contentType = request.headers().getHeaderString("x-ms-blob-content-type");
        if (contentType == null && bodyIsBlob) {
            contentType = request.headers().getHeaderString(HttpHeaders.CONTENT_TYPE);
        }
        metadata.put("Content-Type", usableContentType(contentType));
        BLOB_HTTP_PROPERTY_HEADERS.forEach((requestHeader, responseHeader) -> {
            String value = request.headers().getHeaderString(requestHeader);
            if (value != null) {
                metadata.put(responseHeader, value);
            }
        });
    }

    /**
     * Returns a content type safe to send back, substituting {@code application/octet-stream} - the
     * default {@code Get Blob Properties} documents for a blob with no content type specified - for one
     * that is missing, empty, or not a valid media type.
     */
    private static String usableContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            MediaType.valueOf(contentType);
        } catch (IllegalArgumentException e) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        return contentType;
    }

    /**
     * GET /{container}/{blob}?comp=blocklist[&blocklisttype=committed|uncommitted|all]
     * <p>Returns committed blocks (from blob metadata) and/or uncommitted
     * (staged) blocks, depending on {@code blocklisttype}.
     */
    private Response getBlockList(AzureRequest request, String containerName, String blobName) {
        Response authFailure = authorizeRead(request, containerName, blobName);
        if (authFailure != null) {
            return authFailure;
        }
        String listType = request.queryParams().getOrDefault("blocklisttype", "committed");

        List<BlobModels.BlockItem> committed   = new ArrayList<>();
        List<BlobModels.BlockItem> uncommitted = new ArrayList<>();

        if ("committed".equals(listType) || "all".equals(listType)) {
            findBlob(request, containerName, blobName)
                 .ifPresent(blob -> {
                     String meta = blob.metadata().getOrDefault("CommittedBlocks", "");
                     if (!meta.isBlank()) {
                         for (String entry : meta.split("\\|")) {
                             String[] parts = entry.split(":", 2);
                             if (parts.length == 2) {
                                 try {
                                     committed.add(new BlobModels.BlockItem(parts[0], Long.parseLong(parts[1])));
                                 } catch (NumberFormatException ignored) {
                                     // corrupt entry — skip
                                 }
                             }
                         }
                     }
                 });
        }

        if (("uncommitted".equals(listType) || "all".equals(listType))
                && !request.queryParams().containsKey("snapshot")
                && !request.queryParams().containsKey(VERSION_ID_PARAMETER)) {
            String stagePrefix = blockStagingPrefix(request.accountName(), containerName, blobName);
            store.scan(k -> k.startsWith(stagePrefix)).stream()
                 .map(so -> new BlobModels.BlockItem(so.key(), (long) so.data().length))
                 .forEach(uncommitted::add);
        }

        String body = buildBlockListXml(committed, uncommitted);
        return Response.ok(body).type(MediaType.APPLICATION_XML).build();
    }

    private static String buildBlockListXml(List<BlobModels.BlockItem> committed,
                                            List<BlobModels.BlockItem> uncommitted) {
        XmlBuilder xml = new XmlBuilder()
                .start("BlockList")
                .start("CommittedBlocks");
        appendBlockItems(xml, committed);
        xml.end("CommittedBlocks")
                .start("UncommittedBlocks");
        appendBlockItems(xml, uncommitted);
        return xml.end("UncommittedBlocks")
                .end("BlockList")
                .build();
    }

    private static void appendBlockItems(XmlBuilder xml, List<BlobModels.BlockItem> blocks) {
        for (BlobModels.BlockItem block : blocks) {
            xml.start("Block")
                    .elem("Name", block.Name())
                    .elem("Size", block.Size())
                    .end("Block");
        }
    }

    // ── Block key helpers ─────────────────────────────────────────────────────

    /**
     * Storage key for a single staged block.
     * Format: {@code __blk__:account/container/blobName:blockId}
     * <p>{@code :} is safe as separator — blockIds are Base64 ({@code [A-Za-z0-9+/=]}).
     */
    private static String blockStagingKey(String account, String container,
                                           String blobName, String blockId) {
        return BLK_PREFIX + objKey(account, container, blobName) + ":" + blockId;
    }

    /** Prefix that matches all staged blocks for a given blob. */
    private static String blockStagingPrefix(String account, String container, String blobName) {
        return BLK_PREFIX + objKey(account, container, blobName) + ":";
    }

    private Response authorizeRead(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeRead(
                        request, containerName, blobName, token))
                .orElse(null);
    }

    private Response authorizeList(AzureRequest request, String containerName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeList(request, containerName, token))
                .orElse(null);
    }

    private Response authorizeList(AzureRequest request, String containerName, String path) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeList(request, containerName, path, token))
                .orElse(null);
    }

    private Response authorizeTags(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeTags(request, containerName, blobName, token))
                .orElse(null);
    }

    private Response authorizeFilter(AzureRequest request, String containerName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeFilter(request, containerName, token))
                .orElse(null);
    }

    private Response authorizeCreate(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeCreate(
                        request, containerName, blobName, token))
                .orElse(null);
    }

    private Response authorizeWrite(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeWrite(
                        request, containerName, blobName, token))
                .orElse(null);
    }

    /** Data Lake Lease Path takes Lease Blob's SAS permissions: Write, or for a break Write or Delete. */
    private Response authorizeLease(AzureRequest request, String containerName, String blobName) {
        boolean breakLease = "break".equalsIgnoreCase(request.headers().getHeaderString("x-ms-lease-action"));
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeLease(request, containerName, blobName, token, breakLease))
                .orElse(null);
    }

    private Response authorizeDelete(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeDelete(
                        request, containerName, blobName, token))
                .orElse(null);
    }

    private Response authorizeDeleteVersion(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeDeleteVersion(request, containerName, blobName, token))
                .orElse(null);
    }

    private Response authorizeAppend(AzureRequest request, String containerName, String blobName) {
        return storageSas(request)
                .flatMap(token -> sasAuthorization.authorizeAppend(request, containerName, blobName, token))
                .orElse(null);
    }

    private static Optional<StorageSasToken> storageSas(AzureRequest request) {
        if (request.authContext() == null || request.authContext().type() != AuthType.SAS) {
            return Optional.empty();
        }
        return request.authContext().storageSas();
    }

    /**
     * Parses the entries of a PutBlockList XML body in document order.
     * Each {@code <Latest>}, {@code <Committed>}, or {@code <Uncommitted>} element becomes one
     * entry, keeping the element name: it decides which block list the ID is resolved against.
     */
    private static List<BlockListEntry> parseBlockList(byte[] body) {
        String xml = new String(body, StandardCharsets.UTF_8);
        List<BlockListEntry> entries = new ArrayList<>();
        Matcher m = BLOCK_LIST_PATTERN.matcher(xml);
        while (m.find()) {
            entries.add(new BlockListEntry(m.group(1), m.group(2).trim()));
        }
        return entries;
    }

    /** One PutBlockList entry: the list it names ({@code Latest}, {@code Committed}, {@code Uncommitted}) and its block ID. */
    private record BlockListEntry(String list, String blockId) {
    }

    /**
     * The blob's committed blocks by block ID, as {@code [offset, length]} ranges into its data, read from the
     * {@code CommittedBlocks} metadata a commit records. Empty when there is no blob, the blob has no committed
     * block list (for example one written by Put Blob), or the recorded sizes do not add up to the blob's length.
     * The first occurrence wins if an ID is listed twice.
     */
    private static Map<String, int[]> committedBlockRanges(Optional<StoredObject> existing) {
        if (existing.isEmpty()) {
            return Map.of();
        }
        String meta = existing.get().metadata().getOrDefault("CommittedBlocks", "");
        if (meta.isBlank()) {
            return Map.of();
        }
        int length = existing.get().data().length;
        Map<String, int[]> ranges = new HashMap<>();
        int offset = 0;
        for (String item : meta.split("\\|")) {
            String[] parts = item.split(":", 2);
            if (parts.length != 2) {
                return Map.of();
            }
            int size;
            try {
                size = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return Map.of();
            }
            if (size < 0 || offset + size > length) {
                return Map.of();
            }
            ranges.putIfAbsent(parts[0], new int[] {offset, size});
            offset += size;
        }
        return offset == length ? ranges : Map.of();
    }

    /**
     * The customer-provided key check a read of {@code object} makes: a blob written with a key is read only with
     * that key, and a blob written without one refuses a key.
     */
    private static Response validateCustomerProvidedKey(StoredObject object, String key, String keySha256) {
        String storedKeySha256 = object.metadata().get(CUSTOMER_PROVIDED_KEY_SHA256);
        if (storedKeySha256 == null) {
            return key == null ? null : new AzureErrorResponse("BlobDoesNotUseCustomerSpecifiedEncryption",
                    "The blob does not use customer specified encryption, but customer specified encryption was provided in the request.")
                    .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
        }
        if (key == null) {
            return new AzureErrorResponse("BlobUsesCustomerSpecifiedEncryption",
                    "The blob is encrypted with customer specified encryption, but it was not provided in the request.")
                    .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
        }
        String calculatedKeySha256 = customerProvidedKeySha256(key);
        if (calculatedKeySha256 == null || !calculatedKeySha256.equals(keySha256)) {
            return invalidHeaderValue();
        }
        if (!storedKeySha256.equals(keySha256)) {
            return new AzureErrorResponse("BlobCustomerSpecifiedEncryptionMismatch",
                    "The given customer specified encryption does not match the encryption used to encrypt the blob.")
                    .toXmlResponse(Response.Status.CONFLICT.getStatusCode());
        }
        return null;
    }

    private static String customerProvidedKeySha256(String customerProvidedKey) {
        try {
            byte[] decodedKey = Base64.getDecoder().decode(customerProvidedKey);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(decodedKey);
            return Base64.getEncoder().encodeToString(digest);
        } catch (IllegalArgumentException e) {
            return null;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Whether the request addresses the Data Lake (DFS) endpoint rather than the Blob one. Both share URL
     * shapes, so only the host tells them apart: {@code {account}.dfs.{rest…}}, the same rule the routing
     * filter uses to send the host here, covers both {@code .dfs.core.windows.net} and emulator hostnames
     * such as {@code {account}.dfs.localhost.floci.io}.
     */
    /**
     * A plain {@code HEAD /{filesystem}/} on the Data Lake host. It is decided ahead of authentication
     * because Azure answers an anonymous one with 400 InvalidUri at every public access level.
     */
    private static boolean isPlainRootHead(AzureRequest request, String gatedPath) {
        Map<String, String> query = request.queryParams();
        int slash = gatedPath.indexOf('/');
        return "HEAD".equalsIgnoreCase(request.method())
                && slash > 0 && slash == gatedPath.length() - 1
                && !query.containsKey("action") && !query.containsKey("resource") && !query.containsKey("comp")
                && isDataLakeRequest(request);
    }

    /** Any request to a Data Lake host, and on the path-style address the operations only the Data Lake API has. */
    static boolean isDataLakeRequest(AzureRequest request) {
        return isDataLakeHost(request.host()) || !request.hostAddressed()
                && DataLakeRequestShape.matches(request.method(), request.queryParams()::get, request.headers());
    }

    private static boolean isDataLakeHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalizedHost = host.trim().toLowerCase(Locale.ROOT);
        int portSeparator = normalizedHost.indexOf(':');
        if (portSeparator >= 0) {
            normalizedHost = normalizedHost.substring(0, portSeparator);
        }
        int firstDot = normalizedHost.indexOf('.');
        if (firstDot <= 0) {
            return false;
        }
        int secondDot = normalizedHost.indexOf('.', firstDot + 1);
        return secondDot > 0 && secondDot < normalizedHost.length() - 1
                && normalizedHost.substring(firstDot + 1, secondDot).equals("dfs");
    }

    public void clear() {
        leaseService.exclusively(() -> {
            store.clear();
            leaseService.clear();
            hierarchicalNamespaceOverrides.clear();
            accountAccessTiers.clear();
            publicAccessDisallowedAccounts.clear();
            versions.clear();
            softDelete.clear();
        });
    }

    /**
     * Creates the container when it does not exist, for the ARM container resource. An existing container
     * keeps its record, so its ETag, Last-Modified and Data Lake properties stay as they are, unless the call
     * changes its public access level or its metadata.
     *
     * @param admission    the account, as it was when the ARM request arrived
     * @param publicAccess the level to store ({@code blob}, {@code container}, anything else private), or
     *                     {@code null} to leave an existing container's level as it is
     * @param userMetadata the user metadata to store in place of the container's, or {@code null} to leave it; the
     *                     caller has checked it with {@link #containerMetadataRefusal}
     * @return empty when the account was deleted since {@code admission}, so nothing was written
     */
    public Optional<ContainerVersion> ensureContainer(StorageAccountGate.Admission admission, String containerName,
                                                      String publicAccess, Map<String, String> userMetadata) {
        String key = nsKey(admission.account(), containerName);
        AtomicReference<ContainerVersion> version = new AtomicReference<>();
        leaseService.exclusively(() -> {
            if (!accountGate.admits(admission)) {
                return;
            }
            Optional<StoredObject> existing = readContainer(key);
            if (existing.isEmpty()) {
                StoredObject created = newContainerRecord(publicAccess,
                        Objects.requireNonNullElse(userMetadata, Map.of()));
                store.put(key, created);
                version.set(containerVersion(key, created, true));
                return;
            }
            StoredObject container = withArmProperties(key, existing.get(), publicAccess, userMetadata);
            version.set(containerVersion(key, container, false));
        });
        return Optional.ofNullable(version.get());
    }

    /**
     * Sets an existing container's public access level and metadata, for an ARM container update; empty when there
     * is no such container, or its account was deleted since {@code admission}. A {@code null} level or metadata
     * leaves that as it is.
     */
    public Optional<ContainerVersion> updateContainer(StorageAccountGate.Admission admission, String containerName,
                                                      String publicAccess, Map<String, String> userMetadata) {
        String key = nsKey(admission.account(), containerName);
        AtomicReference<ContainerVersion> version = new AtomicReference<>();
        leaseService.exclusively(() -> {
            if (!accountGate.admits(admission)) {
                return;
            }
            readContainer(key).ifPresent(existing -> version.set(
                    containerVersion(key, withArmProperties(key, existing, publicAccess, userMetadata), false)));
        });
        return Optional.ofNullable(version.get());
    }

    /**
     * Why Azure refuses {@code userMetadata} as a container's metadata, or empty when it takes it: the rules of Set
     * Container Metadata, for the ARM container's {@code metadata}.
     */
    public static Optional<AzureErrorResponse> containerMetadataRefusal(Map<String, String> userMetadata) {
        return ContainerMetadata.refusal(List.copyOf(userMetadata.entrySet()));
    }

    /**
     * The container record with {@code publicAccess} as its level and {@code userMetadata} as its metadata, stored
     * with a new ETag and Last-Modified when that changes either. Every other piece of the record, the stored access
     * policies too, stays.
     */
    private StoredObject withArmProperties(String key, StoredObject container, String publicAccess,
                                           Map<String, String> userMetadata) {
        Map<String, String> metadata = new HashMap<>(container.metadata());
        if (publicAccess != null) {
            metadata.remove(PUBLIC_ACCESS_KEY);
            publicAccessLevelOf(publicAccess).ifPresent(value -> metadata.put(PUBLIC_ACCESS_KEY, value));
        }
        if (userMetadata != null) {
            replaceUserMetadata(metadata, userMetadata);
        }
        if (metadata.equals(container.metadata())) {
            return container;
        }
        StoredObject updated = new StoredObject(container.key(), container.data(), metadata, Instant.now(),
                etags.next());
        store.put(key, updated);
        return updated;
    }

    /** The container's ETag, Last-Modified and level, for the ARM container resource; empty when it does not exist. */
    public Optional<ContainerVersion> containerVersion(String accountName, String containerName) {
        String key = nsKey(accountName, containerName);
        return readContainer(key).map(container -> containerVersion(key, container, false));
    }

    /** The lease of a container (Lease Container) as the data plane reports it, for the ARM container resource. */
    public BlobLeaseService.LeaseView containerLease(String accountName, String containerName) {
        return leaseService.leaseView(BlobLeaseService.containerKey(accountName, containerName));
    }

    /** Every container of the account by name, in name order, for the ARM container list. */
    public List<String> containerNames(String accountName) {
        String prefix = NS_PREFIX + accountName + "/";
        return store.keys().stream()
                .filter(k -> k.startsWith(prefix))
                .map(k -> k.substring(prefix.length()))
                .sorted()
                .toList();
    }

    private ContainerVersion containerVersion(String key, StoredObject container, boolean created) {
        return new ContainerVersion(effectiveEtag(container, key), effectiveLastModified(container), created,
                container.metadata().get(PUBLIC_ACCESS_KEY), userMetadata(container.metadata()));
    }

    /**
     * A container's ETag and Last-Modified, whether the call that answered them created it, its stored public
     * access level ({@code blob} or {@code container}, {@code null} when private) and its user metadata.
     */
    public record ContainerVersion(String etag, Instant lastModified, boolean created, String publicAccess,
                                   Map<String, String> metadata) {}

    /**
     * Reads a container's record. A record stored without an ETag or Last-Modified gets both once, here, so
     * later reads repeat them.
     */
    private Optional<StoredObject> readContainer(String key) {
        Optional<StoredObject> container = store.get(key);
        if (container.isEmpty() || hasVersion(container.get())) {
            return container;
        }
        leaseService.exclusively(() -> store.get(key)
                .filter(stored -> !hasVersion(stored))
                .ifPresent(stored -> store.put(key, new StoredObject(stored.key(), stored.data(), stored.metadata(),
                        effectiveLastModified(stored),
                        stored.etag() == null || stored.etag().isBlank() ? etags.next() : stored.etag()))));
        return store.get(key);
    }

    private static boolean hasVersion(StoredObject container) {
        return container.lastModified() != null && !container.lastModified().equals(Instant.EPOCH)
                && container.etag() != null && !container.etag().isBlank();
    }

    /**
     * A new container's record, with the ETag and Last-Modified it keeps until the container changes, the
     * {@code x-ms-blob-public-access} level it was created with and its user metadata. Only {@code blob} and
     * {@code container} are levels; any other value leaves the container private. Create Container has already
     * refused such a value; the ARM path passes its own {@code None} here.
     */
    private StoredObject newContainerRecord(String publicAccess, Map<String, String> userMetadata) {
        Map<String, String> metadata = new HashMap<>();
        publicAccessLevelOf(publicAccess).ifPresent(level -> metadata.put(PUBLIC_ACCESS_KEY, level));
        replaceUserMetadata(metadata, userMetadata);
        return new StoredObject("", new byte[0], metadata, Instant.now(), etags.next());
    }

    /**
     * The {@code 400 InvalidHeaderValue} Create Container and Set Container ACL answer for an
     * {@code x-ms-blob-public-access} header that names no level, or empty when the header is absent, empty or blank
     * (both mean private), or names {@code blob} or {@code container}. A live probe against Azure on 2026-12-13 got
     * this 400 for {@code foo} on both operations and for {@code off} on Set Container ACL (azure-cli#13100 shows
     * {@code off} refused on Create Container), ahead of the account's
     * {@code allowBlobPublicAccess} check, and took an empty or blank value as private. ARM's {@code None} never
     * reaches here: the ARM container path calls {@link #publicAccessLevelOf} directly.
     */
    private static Optional<Response> publicAccessHeaderRefusal(String header) {
        if (header == null) {
            return Optional.empty();
        }
        if (header.isBlank()) {
            return Optional.empty();
        }
        if (publicAccessLevelOf(header).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(BlobTagException.invalidHeader(PUBLIC_ACCESS_HEADER, header).toResponse());
    }

    /**
     * The {@code 409 PublicAccessNotPermitted} Create Container and Set Container ACL answer when the request carries
     * an {@code x-ms-blob-public-access} header and the account's {@code allowBlobPublicAccess} is false, or empty
     * otherwise. The header's presence is what counts: a live probe against Azure on 2026-12-13 got this 409 for an
     * empty or blank value too, although that value means private, while Set Container ACL without the header
     * answered 200.
     */
    private Optional<Response> publicAccessNotPermittedRefusal(String accountName, String header) {
        if (header == null) {
            return Optional.empty();
        }
        if (publicAccessAllowed(accountName)) {
            return Optional.empty();
        }
        return Optional.of(publicAccessNotPermitted());
    }

    /** The level an {@code x-ms-blob-public-access} header names: only {@code blob} and {@code container} are levels. */
    private static Optional<String> publicAccessLevelOf(String header) {
        if (header == null) {
            return Optional.empty();
        }
        String level = header.trim().toLowerCase(Locale.ROOT);
        if (!BlobAccessGate.PUBLIC_ACCESS_LEVELS.contains(level)) {
            return Optional.empty();
        }
        return Optional.of(level);
    }

    /**
     * The public access level that lets an anonymous caller in: the container's stored level, or empty when it is
     * private, does not exist, or its account's {@code allowBlobPublicAccess} is false. That setting overrides every
     * container of the account but leaves their stored levels as they are.
     */
    private Optional<String> publicAccessLevel(String accountName, String containerName) {
        if (!publicAccessAllowed(accountName)) {
            return Optional.empty();
        }
        return readContainer(nsKey(accountName, containerName))
                .map(container -> container.metadata().get(PUBLIC_ACCESS_KEY));
    }

    /**
     * Writes a block blob on behalf of another emulated service (for example Event Grid
     * dead-lettering), with the same stored shape a {@code Put Blob} request produces. Unlike the
     * data-plane path it never creates the container.
     *
     * @return {@code false} when the container does not exist or its account was deleted, so nothing was written
     */
    public boolean putBlockBlob(String accountName, String containerName, String blobName,
                                byte[] data, String contentType) {
        StorageAccountGate.Admission admission = accountGate.admit(accountName);
        AtomicBoolean written = new AtomicBoolean(false);
        leaseService.exclusively(() -> {
            if (!accountGate.admits(admission)) {
                return;
            }
            if (store.get(nsKey(accountName, containerName)).isEmpty()) {
                return;
            }
            String key = objKey(accountName, containerName, blobName);
            Map<String, String> metadata = new HashMap<>();
            metadata.put("BlobType", "BlockBlob");
            metadata.put("Content-Type", usableContentType(contentType));
            metadata.put("Name", blobName);
            Optional<StoredObject> existing = store.get(key);
            metadata.put(CREATION_TIME_KEY, createdOn(existing).toString());
            versions.write(accountName, key, existing,
                    new StoredObject(blobName, data, metadata, Instant.now(), etags.next()), Set.of());
            written.set(true);
        });
        return written.get();
    }

    public void setHierarchicalNamespaceEnabled(String accountName, boolean enabled) {
        hierarchicalNamespaceOverrides.put(accountName, enabled);
    }

    public void removeHierarchicalNamespaceOverride(String accountName) {
        hierarchicalNamespaceOverrides.remove(accountName);
    }

    public void setAccountAccessTier(String accountName, String tier) {
        accountAccessTiers.put(accountName.toLowerCase(Locale.ROOT), tier);
    }

    /** The account's ARM {@code isVersioningEnabled}, off until its {@code blobServices/default} turns it on. */
    public void setVersioningEnabled(String accountName, boolean enabled) {
        versions.setEnabled(accountName, enabled);
    }

    /**
     * The settings of an ARM {@code blobServices/default}, both at once: a delete in between could find versioning
     * already off and the policy not yet on.
     */
    public void setBlobService(String accountName, boolean versioning, BlobDeleteRetention policy) {
        leaseService.exclusively(() -> {
            setVersioningEnabled(accountName, versioning);
            setDeleteRetention(accountName, policy);
        });
    }

    /** The account's ARM {@code deleteRetentionPolicy}, or null when its {@code blobServices/default} has none. */
    public void setDeleteRetention(String accountName, BlobDeleteRetention policy) {
        leaseService.exclusively(() -> {
            if (policy == null) {
                softDelete.remove(accountName);
            } else {
                softDelete.set(accountName, policy);
            }
        });
    }

    /** {@link #setDeleteRetention} at startup: a policy that Set Blob Service Properties set since then stays. */
    public void restoreDeleteRetention(String accountName, BlobDeleteRetention policy) {
        if (softDelete.setting(accountName).isEmpty()) {
            setDeleteRetention(accountName, policy);
        }
    }

    public void removeAccountAccessTier(String accountName) {
        accountAccessTiers.remove(accountName.toLowerCase(Locale.ROOT));
    }

    /**
     * Drops the account's blob service properties (its CORS rules and delete retention policy): they are the
     * account's data, gone with it.
     */
    public void removeServiceProperties(String accountName) {
        leaseService.exclusively(() -> {
            store.delete(corsKey(accountName));
            softDelete.remove(accountName);
        });
    }

    /**
     * The account's ARM {@code allowBlobPublicAccess}, its default applied by the caller: {@code false} turns public
     * access off. An account with no ARM resource keeps it on.
     */
    public void setAllowBlobPublicAccess(String accountName, boolean allowed) {
        String account = accountName.toLowerCase(Locale.ROOT);
        if (allowed) {
            publicAccessDisallowedAccounts.remove(account);
            return;
        }
        publicAccessDisallowedAccounts.add(account);
    }

    /** Whether a container of this account may have a public access level and serve anonymous reads with it. */
    public boolean publicAccessAllowed(String accountName) {
        return !publicAccessDisallowedAccounts.contains(accountName.toLowerCase(Locale.ROOT));
    }

    private String accountAccessTier(String accountName) {
        return accountAccessTiers.getOrDefault(accountName.toLowerCase(Locale.ROOT), "Hot");
    }

    private boolean isHierarchicalNamespaceEnabled(String accountName) {
        return hierarchicalNamespaceOverrides.getOrDefault(accountName,
                config.services().blob().hierarchicalNamespaceAccounts().contains(accountName));
    }

    static String nsKey(String accountName, String containerName) {
        return NS_PREFIX + accountName + "/" + containerName;
    }

    private static String corsKey(String accountName) {
        return SERVICE_PROPS_PREFIX + accountName + "/cors";
    }

    private static String objKey(String accountName, String containerName, String blobName) {
        return accountName + "/" + containerName + "/" + blobName;
    }

    private static String snapshotKey(String accountName, String containerName, String blobName, String snapshot) {
        return snapshotPrefix(accountName, containerName, blobName) + snapshot;
    }

    private static String snapshotPrefix(String accountName, String containerName, String blobName) {
        return SNAPSHOT_PREFIX + objKey(accountName, containerName, blobName) + ":";
    }

    private List<String> snapshotKeys(String accountName, String containerName, String blobName) {
        String containerPrefix = SNAPSHOT_PREFIX + accountName + "/" + containerName + "/";
        return store.keys().stream()
                .filter(key -> key.startsWith(containerPrefix))
                .filter(key -> store.get(key).map(StoredObject::key).filter(blobName::equals).isPresent())
                .toList();
    }

    private static Map<String, String> readUserMetadata(AzureRequest request) {
        Map<String, String> metadata = new HashMap<>();
        request.headers().getRequestHeaders().forEach((name, values) -> {
            if (name.toLowerCase(Locale.ROOT).startsWith("x-ms-meta-") && !values.isEmpty()) {
                metadata.put(USER_METADATA_PREFIX + name.substring("x-ms-meta-".length()).toLowerCase(Locale.ROOT),
                        values.get(0));
            }
        });
        return metadata;
    }

    private static Map<String, String> userMetadata(Map<String, String> storedMetadata) {
        return storedMetadata.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(USER_METADATA_PREFIX))
                .collect(Collectors.toMap(
                        entry -> entry.getKey().substring(USER_METADATA_PREFIX.length()),
                        Map.Entry::getValue,
                        (left, right) -> right,
                        LinkedHashMap::new
                ));
    }

    /**
     * Creation time to record when writing a blob: an overwrite preserves the original
     * creation time, a first write stamps now. Azure reports creation time independently
     * of last-modified, so it must not be re-derived on later writes or metadata updates.
     */
    private static Instant createdOn(Optional<StoredObject> existing) {
        return existing.map(BlobServiceHandler::creationTime).orElseGet(Instant::now);
    }

    /**
     * Creation time of a stored blob. Falls back to last-modified for blobs persisted
     * before {@code CreationTime} was recorded (reloaded from a persistent backend).
     */
    static Instant creationTime(StoredObject so) {
        String stored = so.metadata().get(CREATION_TIME_KEY);
        return stored == null ? so.lastModified() : Instant.parse(stored);
    }

    private static void addUserMetadataHeaders(Response.ResponseBuilder rb, Map<String, String> storedMetadata) {
        userMetadata(storedMetadata).forEach((key, value) -> rb.header("x-ms-meta-" + key, value));
    }

    private static boolean includes(AzureRequest request, String value) {
        List<String> multi = request.queryParamsMulti().get("include");
        if (multi != null && !multi.isEmpty()) {
            return multi.stream().anyMatch(entry -> includes(entry, value));
        }
        return includes(request.queryParams().get("include"), value);
    }

    private static boolean includes(String include, String value) {
        if (include == null || include.isBlank()) {
            return false;
        }
        return Arrays.stream(include.split(","))
                .map(String::trim)
                .anyMatch(value::equalsIgnoreCase);
    }

    /**
     * The conditions of a write: {@code If-Match}, {@code If-None-Match}, the two dates, then {@code x-ms-if-tags}.
     * A condition that is not met answers 412 ConditionNotMet.
     */
    private static Response validateBlobConditions(AzureRequest request, Optional<StoredObject> object) {
        Response combination = validateConditionCombination(request);
        if (combination != null) {
            return combination;
        }
        Response etagFailure = validateEtagConditions(request, object);
        if (etagFailure != null) {
            return etagFailure;
        }
        // An ETag condition that holds decides the request: If-Match is evaluated in place of If-Unmodified-Since,
        // and If-None-Match in place of If-Modified-Since, as Azurite's write validator does.
        boolean etagDecides = request.headers().getHeaderString(HttpHeaders.IF_MATCH) != null
                || request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH) != null;
        if (!etagDecides && object.isPresent() && !dateConditionsMet(request, object.get())) {
            return conditionNotMet();
        }
        return validateIfTags(request, object);
    }

    /**
     * The combinations a write accepts: at most two of the four conditional headers, and two only as
     * {@code If-Match} with {@code If-Unmodified-Since} or {@code If-None-Match} with {@code If-Modified-Since}.
     * Any other is {@code 400 MultipleConditionHeadersNotSupported}, as in Azurite's write validator.
     */
    private static Response validateConditionCombination(AzureRequest request) {
        boolean ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH) != null;
        boolean ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH) != null;
        boolean ifModifiedSince = request.headers().getHeaderString(HttpHeaders.IF_MODIFIED_SINCE) != null;
        boolean ifUnmodifiedSince = request.headers().getHeaderString(HttpHeaders.IF_UNMODIFIED_SINCE) != null;
        int present = (ifMatch ? 1 : 0) + (ifNoneMatch ? 1 : 0) + (ifModifiedSince ? 1 : 0) + (ifUnmodifiedSince ? 1 : 0);
        boolean allowed = present < 2 || present == 2 && ifNoneMatch == ifModifiedSince;
        return allowed ? null : new AzureErrorResponse("MultipleConditionHeadersNotSupported",
                "Multiple condition headers are not supported.").toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /**
     * The ETags and {@code x-ms-if-tags}, without the dates, for Data Lake Append Data, whose operation declares no
     * conditional header.
     */
    private static Response validateEtagAndTagConditions(AzureRequest request, Optional<StoredObject> object) {
        Response etagFailure = validateEtagConditions(request, object);
        return etagFailure != null ? etagFailure : validateIfTags(request, object);
    }

    /**
     * The ETags and {@code x-ms-if-tags} on a read of an existing blob (Get Blob, Get Blob Properties, Get Blob
     * Metadata), without the dates. Unlike a write, a read answers an {@code If-None-Match} that matches with
     * {@code 304 Not Modified}, which is how a client revalidates what it has cached, and refuses
     * {@code If-None-Match: *} with {@code 400 UnsatisfiableCondition}, as Azurite's read validator does. A failed
     * {@code If-Match} is still {@code 412}.
     */
    private static Response validateReadConditions(AzureRequest request, StoredObject object) {
        String ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH);
        if (ifMatch != null && !etagMatches(ifMatch, object.etag())) {
            return conditionNotMet();
        }
        String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null && "*".equals(ifNoneMatch.trim())) {
            return new AzureErrorResponse("UnsatisfiableCondition",
                    "The request includes an unsatisfiable condition for this operation.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (ifNoneMatch != null && etagMatches(ifNoneMatch, object.etag())) {
            return Response.notModified()
                    .header("x-ms-error-code", "ConditionNotMet")
                    .header("ETag", object.etag())
                    .header("Last-Modified", RFC1123_DATE_TIME.format(object.lastModified()))
                    .build();
        }
        return validateIfTags(request, Optional.of(object));
    }

    private static Response validateEtagConditions(AzureRequest request, Optional<StoredObject> object) {
        String ifMatch = request.headers().getHeaderString(HttpHeaders.IF_MATCH);
        if (ifMatch != null && object.map(StoredObject::etag).filter(etag -> etagMatches(ifMatch, etag)).isEmpty()) {
            return conditionNotMet();
        }
        String ifNoneMatch = request.headers().getHeaderString(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null && object.map(StoredObject::etag).filter(etag -> etagMatches(ifNoneMatch, etag)).isPresent()) {
            return conditionNotMet();
        }
        return null;
    }

    private static Response conditionNotMet() {
        return new AzureErrorResponse("ConditionNotMet", "The condition specified using HTTP conditional header(s) is not met.")
                .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
    }

    /**
     * {@code If-Modified-Since} and {@code If-Unmodified-Since} on a write, against the blob's {@code Last-Modified}
     * to the second, the precision it is served with. As in Azurite, a blob that does not exist yet has no date to
     * test, and a date that does not parse is not a condition.
     */
    private static boolean dateConditionsMet(AzureRequest request, StoredObject object) {
        Instant lastModified = object.lastModified().truncatedTo(ChronoUnit.SECONDS);
        Optional<Instant> ifModifiedSince = httpDate(request.headers().getHeaderString(HttpHeaders.IF_MODIFIED_SINCE));
        Optional<Instant> ifUnmodifiedSince =
                httpDate(request.headers().getHeaderString(HttpHeaders.IF_UNMODIFIED_SINCE));
        return ifModifiedSince.map(lastModified::isAfter).orElse(true)
                && ifUnmodifiedSince.map(since -> !lastModified.isAfter(since)).orElse(true);
    }

    /**
     * {@code x-ms-if-tags}: the operation proceeds only when the blob's tags satisfy the expression.
     * A blob that does not exist yet has no tags to test, so the condition is not evaluated.
     */
    private static Response validateIfTags(AzureRequest request, Optional<StoredObject> object) {
        String ifTags = request.headers().getHeaderString(BlobTagQuery.IF_TAGS_HEADER);
        if (ifTags == null || object.isEmpty()) {
            return null;
        }
        try {
            if (!BlobTagQuery.condition(ifTags).matches(BlobTags.of(object.get().metadata()), null)) {
                return new AzureErrorResponse("ConditionNotMet",
                        "The condition specified using HTTP conditional header(s) is not met.")
                        .toXmlResponse(Response.Status.PRECONDITION_FAILED.getStatusCode());
            }
            return null;
        } catch (BlobTagException e) {
            return e.toResponse();
        }
    }

    private static boolean etagMatches(String condition, String etag) {
        if ("*".equals(condition.trim())) {
            return true;
        }
        return Arrays.stream(condition.split(","))
                .map(String::trim)
                .map(BlobServiceHandler::unquote)
                .anyMatch(candidate -> candidate.equals(unquote(etag)));
    }

    private static String unquote(String value) {
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
