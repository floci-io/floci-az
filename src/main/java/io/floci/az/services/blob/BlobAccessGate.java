package io.floci.az.services.blob;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AuthContext;
import io.floci.az.core.AuthType;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.auth.AuthenticationFailed;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.core.auth.StorageAccessRefusal;
import io.floci.az.core.auth.StorageAudiences;
import io.floci.az.core.auth.StorageChallenge;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.auth.StorageSasToken;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.entra.TokenValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * {@code parity-overrides.strict-storage-access} for the Blob data plane: the credential check Azure makes before
 * any operation runs. A request passes with an account key signature (Shared Key, Shared Key Lite, account SAS), a
 * service or user delegation SAS whose signature matches, a Bearer token this emulator's Entra issued for storage, or
 * anonymously when the container's public access level allows the read (on the Data Lake host that includes the
 * root path's status and access control at both public levels and the filesystem-level reads at level
 * {@code container}, probed on 2026-12-12; never {@code checkAccess} or the root's plain HEAD, which Azure rejects
 * with 400 InvalidUri, floci-io/floci-az#955). Permission checks of a SAS stay
 * with each operation; this gate also checks the few operations that have none of their own: service properties,
 * Lease Container, Lease Blob and Data Lake rename for an account SAS, Lease Blob and Data Lake rename for a
 * service or user delegation SAS, and a Blob Batch parent request for any SAS. A SAS's signed protocol
 * ({@code spr}) is checked here too, the rename source's own SAS included. A service or user delegation SAS never
 * reaches a container's creation, deletion, lease, properties or metadata.
 * Storage RBAC also enables this gate and checks direct grants after bearer validation.
 */
@ApplicationScoped
public class BlobAccessGate {

    /** {@code x-ms-blob-public-access} values: blob reads only, or blob reads plus container reads and listing. */
    static final Set<String> PUBLIC_ACCESS_LEVELS = Set.of("blob", "container");

    private final EmulatorConfig config;
    private final StorageSasAuthorization sasAuthorization;
    private final TokenValidator tokenValidator;
    private final BlobRoleAccess roles;

    @Inject
    public BlobAccessGate(EmulatorConfig config, StorageSasAuthorization sasAuthorization,
                          TokenValidator tokenValidator, BlobRoleAccess roles) {
        this.config = config;
        this.sasAuthorization = sasAuthorization;
        this.tokenValidator = tokenValidator;
        this.roles = roles;
    }

    /**
     * The refusal for a request that carries no credential the Blob service accepts, or empty when it may go on.
     *
     * @param path        the resource path after the account ({@code container/blob}, or empty at the service)
     * @param publicLevel the public access level of a container in this account, empty when private or missing, and
     *                    empty for every container when the account's {@code allowBlobPublicAccess} is false. It
     *                    alone decides: a live probe against Azure on 2026-12-13 refused an anonymous read on an
     *                    account that disallows public access with the same {@code 401 NoAuthenticationInformation}
     *                    and challenge as a private container
     */
    public Optional<Response> refusal(AzureRequest request, String path,
                                      Function<String, Optional<String>> publicLevel) {
        boolean rbac = config.services().authorization().storageRbac();
        if (!config.strictStorageAccess() && !rbac) {
            return Optional.empty();
        }
        AuthContext auth = request.authContext();
        if (auth == null) {
            return Optional.of(authorizationFailure());
        }
        String[] parts = path.split("/", 2);
        String container = parts[0];
        String blob = parts.length > 1 && !parts[1].isEmpty() ? parts[1] : null;
        if (auth.type() == AuthType.SHARED_KEY) {
            return auth.signingKey().isPresent() ? Optional.empty() : Optional.of(AuthenticationFailed.xml(
                    Optional.of("The MAC signature found in the HTTP request is not the same as any computed signature.")));
        }
        if (auth.type() == AuthType.SAS) {
            return sasRefusal(request, auth, container, blob);
        }
        if (auth.type() == AuthType.BEARER) {
            return bearerRefusal(request).or(() -> {
                if (rbac && !roles.permits(request, container)) {
                    return Optional.of(StorageAccessRefusal.permissionMismatch().toXml());
                }
                return Optional.empty();
            });
        }
        return anonymousRefusal(request, container, blob, publicLevel, () -> noAuthenticationInformation(request));
    }

    boolean permitsSource(AzureRequest request, String account, String container, boolean rename, boolean explicit) {
        if (!config.services().authorization().storageRbac()) {
            return true;
        }
        BearerClaims caller = explicit
                ? BearerClaims.parse(request.headers().getHeaderString("x-ms-copy-source-authorization"))
                : BearerClaims.of(request);
        return roles.permitsSource(request, caller, account, container, rename ? "DELETE" : "GET");
    }

    private Optional<Response> sasRefusal(AzureRequest request, AuthContext auth, String container, String blob) {
        Optional<StorageSasToken> token = auth.storageSas();
        if (token.isEmpty()) {
            return Optional.of(AuthenticationFailed.xml(Optional.empty()));
        }
        Optional<StorageAccessRefusal> wrongProtocol = StorageAccessRefusal.protocolRefusal(request, token.get());
        if (wrongProtocol.isPresent()) {
            return wrongProtocol.map(StorageAccessRefusal::toXml);
        }
        if (!token.get().isAccountSas() && container.isEmpty()) {
            // A service SAS names a container or blob; nothing at the service level is reachable with one.
            return Optional.of(authorizationFailure());
        }
        String scope = container.isEmpty() ? null : container;
        Optional<Response> unauthenticated =
                sasAuthorization.authenticate(request, scope, signedPath(request, blob, token.get()), token.get());
        if (unauthenticated.isPresent()) {
            return unauthenticated;
        }
        if (isBatch(request, blob)) {
            return batchRefusal(request, container, token.get());
        }
        if (!token.get().isAccountSas()) {
            return serviceSasRefusal(request, container, blob, token.get());
        }
        String[] permissions = uncheckedOperationPermissions(request, container, blob, token.get());
        if (permissions.length == 0) {
            return Optional.empty();
        }
        Optional<Response> refused =
                sasAuthorization.authorizeAccountSas(request, scope, blob, token.get(), permissions);
        if (refused.isPresent() || blob == null || !isDataLakeRename(request)) {
            return refused;
        }
        return renameSourceRefusal(request, request.headers().getHeaderString("x-ms-rename-source"));
    }

    /**
     * The path a SAS signature is checked over. List Paths ({@code GET ?resource=filesystem}) addresses the
     * filesystem and names the directory it lists in {@code directory}; a directory SAS ({@code sr=d}) is signed
     * over that directory, and Learn's user delegation SAS page says it grants the list of blobs in the directory.
     * The handler then checks the list permission and the directory's scope.
     */
    private static String signedPath(AzureRequest request, String blob, StorageSasToken token) {
        if (blob != null) {
            return blob;
        }
        if (!"d".equals(token.resource())) {
            return null;
        }
        if (!BlobServiceHandler.isDataLakeRequest(request)) {
            return null;
        }
        if (!"GET".equalsIgnoreCase(request.method())) {
            return null;
        }
        if (!"filesystem".equals(request.queryParams().get("resource"))) {
            return null;
        }
        return request.queryParams().get("directory");
    }

    /** Blob Batch: {@code POST ?comp=batch} at the service or on a container, never on a blob. */
    private static boolean isBatch(AzureRequest request, String blob) {
        if (blob != null) {
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.method())) {
            return false;
        }
        return "batch".equals(request.queryParams().get("comp"));
    }

    /**
     * The parent request of a Blob Batch with a SAS, which Learn's Blob Batch page says needs Write ({@code w}): an
     * account SAS for the Blob service ({@code ss=b}) and objects ({@code srt=o}), at either scope; a service or user
     * delegation SAS on the batch's container. Each sub-request is still checked with its own credential.
     */
    private Optional<Response> batchRefusal(AzureRequest request, String container, StorageSasToken token) {
        if (token.isAccountSas()) {
            return StorageAccessRefusal.accountScopeRefusal(token, 'b', 'o', sas -> sas.hasPermission('w'))
                    .map(StorageAccessRefusal::toXml);
        }
        return sasAuthorization.authorizeWrite(request, container, null, token);
    }

    /** A Data Lake rename: Path - Create with {@code x-ms-rename-source}. */
    private static boolean isDataLakeRename(AzureRequest request) {
        return request.headers().getHeaderString("x-ms-rename-source") != null
                && BlobServiceHandler.isDataLakeRequest(request);
    }

    /**
     * The account SAS permissions, any one of which will do, for the operations that have no permission check of
     * their own: Get and Set Blob Service Properties ({@code r}, {@code w}), Lease Container and Lease Blob
     * ({@code w}; a break from version 2017-07-29 also takes {@code d}, as Learn's account SAS table has it) and a
     * Data Lake rename, which writes the new path and removes the old one (create or write, and delete). Empty for
     * every other operation, which checks its permission where it runs.
     */
    static String[] uncheckedOperationPermissions(
            AzureRequest request, String container, String blob, StorageSasToken token) {
        String method = request.method();
        Map<String, String> query = request.queryParams();
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        boolean serviceProperties = "service".equals(query.get("restype")) && "properties".equals(query.get("comp"));
        if (container.isEmpty() && serviceProperties) {
            return new String[] {read ? "r" : "w"};
        }
        if (container.isEmpty() || !"PUT".equalsIgnoreCase(method)) {
            return new String[0];
        }
        if (blob == null) {
            return isContainerLease(request) ? leasePermissions(request, token) : new String[0];
        }
        if (isDataLakeRename(request)) {
            return new String[] {"cd", "wd"};
        }
        if (!"lease".equals(query.get("comp"))) {
            return new String[0];
        }
        return leasePermissions(request, token);
    }

    /**
     * Lease Container or Lease Blob with an account SAS: Write ({@code w}), or for a break Write or, from version
     * 2017-07-29, Delete ({@code d}) (Create an account SAS, footnote 1). The version is the request's
     * {@code x-ms-version}, or the SAS's {@code sv} when it sends none
     * ({@link StorageSasAuthorization#deleteBreaksLease}). The handler applies the same rule to Lease Container
     * without the switch.
     */
    static String[] leasePermissions(AzureRequest request, StorageSasToken token) {
        if (!isBreakLease(request)) {
            return new String[] {"w"};
        }
        if (!StorageSasAuthorization.deleteBreaksLease(request, token)) {
            return new String[] {"w"};
        }
        return new String[] {"w", "d"};
    }

    private static boolean isBreakLease(AzureRequest request) {
        return "break".equalsIgnoreCase(request.headers().getHeaderString("x-ms-lease-action"));
    }

    /** Lease Container: {@code PUT /{container}?restype=container&comp=lease}. */
    private static boolean isContainerLease(AzureRequest request) {
        Map<String, String> query = request.queryParams();
        return "container".equals(query.get("restype")) && "lease".equals(query.get("comp"));
    }

    /**
     * A service or user delegation SAS for the operations with no permission check of their own. Learn's Create a
     * service SAS and Create a user delegation SAS pages give the same list of what neither grants: a container is
     * never created, deleted, leased, or has its properties or metadata read or written with one, so those answer
     * AuthorizationFailure whatever the SAS's permissions. Lease Blob needs Write ({@code w}), or for a break Write or
     * Delete ({@code d}). A Data Lake rename needs Move ({@code m}) or Write ({@code w}) on the destination, and
     * Move or Read and Delete on the source, which must carry its own SAS ({@link #renameSourceRefusal}). Every other
     * operation checks its permission where it runs.
     */
    private Optional<Response> serviceSasRefusal(AzureRequest request, String container, String blob,
                                                 StorageSasToken token) {
        if (blob == null && isContainerManagement(request)) {
            return Optional.of(authorizationFailure());
        }
        if (blob == null || !"PUT".equalsIgnoreCase(request.method())) {
            return Optional.empty();
        }
        if (isDataLakeRename(request)) {
            return renameRefusal(request, container, blob, token);
        }
        if (!"lease".equals(request.queryParams().get("comp"))) {
            return Optional.empty();
        }
        return sasAuthorization.authorizeLease(request, container, blob, token, isBreakLease(request));
    }

    /**
     * A container request no service SAS reaches: Create, Delete and Get Container Properties
     * ({@code ?restype=container}), Container Metadata and Lease Container ({@code comp=metadata}, {@code comp=lease}),
     * and every Data Lake filesystem operation but List Paths ({@code GET ?resource=filesystem}). List Blobs, Find
     * Blobs by Tags, Blob Batch ({@link #batchRefusal}), the container ACL (refused where it runs) and the Data Lake
     * root path operations ({@code action=...}) are left to their own checks.
     */
    static boolean isContainerManagement(AzureRequest request) {
        Map<String, String> query = request.queryParams();
        if (BlobServiceHandler.isDataLakeRequest(request) && "filesystem".equals(query.get("resource"))) {
            return !"GET".equalsIgnoreCase(request.method());
        }
        if (!"container".equals(query.get("restype"))) {
            return false;
        }
        String comp = query.get("comp");
        return comp == null || "metadata".equals(comp) || "lease".equals(comp);
    }

    private Optional<Response> renameRefusal(AzureRequest request, String container, String blob,
                                             StorageSasToken token) {
        Optional<Response> destination = sasAuthorization.authorizeRenameDestination(request, container, blob, token);
        if (destination.isPresent()) {
            return destination;
        }
        return renameSourceRefusal(request, request.headers().getHeaderString("x-ms-rename-source"));
    }

    /**
     * The source side of a Data Lake rename, whatever SAS the destination request carries. The source is checked with
     * the SAS its {@code x-ms-rename-source} value carries ({@code /{filesystem}/{path}?{sas}}), as Learn's Path -
     * Create gives the format and as the clients send it: Hadoop ABFS ({@code AbfsDfsClient.renamePath}) appends the
     * source's SAS under auth type SAS, which includes a fixed account SAS token, and the JavaScript SDK's
     * {@code move()} sends the source client's URL query, whatever SAS that client holds.
     *
     * <p>A source without a SAS is refused with {@code 403 AuthorizationPermissionMismatch} before anything moves,
     * whatever the destination's SAS grants: a live probe against Azure on 2026-12-13 got that answer for a bare source
     * path under a container SAS ({@code sp=m}, {@code cwd}, {@code rw}, {@code racwdlm}), a directory SAS, a blob
     * SAS ({@code sp=m}) and an account SAS ({@code srt=o}, {@code sp=wd} and {@code sp=cd}), and renamed (201) once
     * the source carried its own SAS, a source SAS of Move alone with a destination SAS of Move alone being enough. A
     * second probe that day got the same 403 for a user delegation SAS, with a bare source and with a source whose
     * query holds no SAS ({@code ?timeout=30}), and a rename once the source carried a user delegation SAS of its own.
     * A rename authorized by Shared Key or Bearer never gets here and takes a bare source.</p>
     */
    private Optional<Response> renameSourceRefusal(AzureRequest request, String renameSource) {
        BlobServiceHandler.RenameSource source = BlobServiceHandler.parseDataLakeRenameSource(renameSource);
        if (source == null) {
            // A malformed source is the handler's 400 (InvalidSourceUri), not an authorization failure.
            return Optional.empty();
        }
        int queryStart = renameSource.indexOf('?');
        if (queryStart < 0) {
            return Optional.of(StorageAccessRefusal.permissionMismatch().toXml());
        }
        String rawQuery = renameSource.substring(queryStart + 1);
        Map<String, List<String>> multi = CopySource.queryParameters(rawQuery);
        Map<String, String> single = new LinkedHashMap<>();
        multi.forEach((name, values) -> single.put(name, values.getFirst()));
        Optional<StorageSasToken> sourceToken = StorageSasToken.from(single);
        if (sourceToken.isEmpty()) {
            return Optional.of(StorageAccessRefusal.permissionMismatch().toXml());
        }
        // The source's SAS travels in the rename request itself, so the rename's own scheme is the one it came over.
        Optional<StorageAccessRefusal> wrongProtocol = StorageAccessRefusal.protocolRefusal(request, sourceToken.get());
        if (wrongProtocol.isPresent()) {
            return wrongProtocol.map(StorageAccessRefusal::toXml);
        }
        String path = source.filesystem() + "/" + source.path();
        AzureRequest sourceRequest = new AzureRequest("PUT", request.accountName(), request.serviceType(), path,
                new SyntheticHttpHeaders(Map.of()), InputStream.nullInputStream(), single, multi, null,
                request.secure(), request.host(), request.remoteAddress(), path, rawQuery, request.authority())
                .withScope(request.scope());
        return sourceRefusalWith(sourceRequest, source, sourceToken.get());
    }

    /**
     * The rename source checked with {@code token}: an account SAS needs create or write, and delete, as on the
     * destination; a service or user delegation SAS needs Move ({@code m}), or Read ({@code r}) and Delete
     * ({@code d}).
     */
    private Optional<Response> sourceRefusalWith(AzureRequest request, BlobServiceHandler.RenameSource source,
                                                 StorageSasToken token) {
        if (token.isAccountSas()) {
            return sasAuthorization.authorizeAccountSas(request, source.filesystem(), source.path(), token, "cd", "wd");
        }
        return sasAuthorization.authorizeRenameSource(request, source.filesystem(), source.path(), token);
    }

    private Optional<Response> bearerRefusal(AzureRequest request) {
        Set<String> audiences =
                StorageAudiences.forRequest(request, config.cloud().defaultCloud(), CloudSuffix.BLOB, CloudSuffix.DFS);
        return tokenValidator.validate(request.headers().getHeaderString("Authorization"), audiences::contains)
                .map(rejection -> StorageAccessRefusal.invalidAuthenticationInfo(
                        rejection.message(), StorageChallenge.header(request, config)).toXml());
    }

    /**
     * Whether the request's {@code x-ms-copy-source-authorization} carries a Bearer token that this emulator's Entra
     * issued for the source account's storage, in the cloud the request addresses. The From URL operations (Put Blob
     * From URL, Put Block From URL, Append Block From URL, Copy Blob From URL) read the source with it; Entra is the
     * only scheme that header takes.
     */
    public boolean acceptsCopySourceBearer(AzureRequest request, String sourceAccount) {
        String authorization = request.headers().getHeaderString("x-ms-copy-source-authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        Set<String> audiences = StorageAudiences.forAccount(request, config.cloud().defaultCloud(), sourceAccount,
                CloudSuffix.BLOB, CloudSuffix.DFS);
        return tokenValidator.validate(authorization, audiences::contains).isEmpty();
    }

    /**
     * Azure lets an anonymous caller read a blob in a container whose level is {@code blob} or {@code container},
     * and read the container's properties or list its blobs only at {@code container}. On the Data Lake host the
     * root path's {@code getStatus} and {@code getAccessControl} ({@link #isAnonymousDataLakeRootRead}) are open at
     * both levels, the filesystem-level reads of {@link #isAnonymousDataLakeFilesystemRead} at {@code container}
     * only, and {@code checkAccess} is always refused, as is the root's plain HEAD, which Azure answers with
     * 400 InvalidUri (floci-io/floci-az#955) and the gate cannot produce. All of these Data Lake answers were probed at both
     * levels on 2026-12-12. Everything else, including
     * any write and a blob's sub-resources ({@code comp}) other than its metadata and committed block list, is
     * refused with what {@code refused} builds, only once the request is refused.
     */
    private static Optional<Response> anonymousRefusal(AzureRequest request, String container, String blob,
                                                       Function<String, Optional<String>> publicLevel,
                                                       Supplier<Response> refused) {
        if (!"GET".equalsIgnoreCase(request.method()) && !"HEAD".equalsIgnoreCase(request.method())) {
            return Optional.of(refused.get());
        }
        if (isDataLakeCheckAccess(request)) {
            return Optional.of(refused.get());
        }
        if (container.isEmpty()) {
            return Optional.of(refused.get());
        }
        Optional<String> level = publicLevel.apply(container);
        if (level.isEmpty()) {
            return Optional.of(refused.get());
        }
        Map<String, String> query = request.queryParams();
        if (blob != null) {
            return anonymousBlobReadRefusal(query, refused);
        }
        if (isAnonymousDataLakeRootRead(request)) {
            return Optional.empty();
        }
        if (!"container".equals(level.get())) {
            return Optional.of(refused.get());
        }
        if (isAnonymousDataLakeFilesystemRead(request)) {
            return Optional.empty();
        }
        if (!"container".equals(query.get("restype"))) {
            return Optional.of(refused.get());
        }
        String comp = query.get("comp");
        if (comp == null || "list".equals(comp)) {
            return Optional.empty();
        }
        return Optional.of(refused.get());
    }

    /**
     * Path - Get Properties with {@code action=checkAccess} evaluates an identity's permissions, so Azure asks for one
     * ({@code 401 NoAuthenticationInformation}) even on a public container, while it serves {@code getAccessControl}
     * anonymously.
     */
    static boolean isDataLakeCheckAccess(AzureRequest request) {
        return BlobServiceHandler.isDataLakeRequest(request)
                && "checkAccess".equals(request.queryParams().get("action"));
    }

    /**
     * The filesystem-level reads an anonymous caller makes at public access level {@code container} on the Data Lake
     * host: Path - List ({@code GET ?resource=filesystem}) and Filesystem - Get Properties
     * ({@code HEAD ?resource=filesystem}), with no {@code action}. Probed against Azure on 2026-12-12 at both
     * levels: served at {@code container}, refused with 401 at {@code blob}. The caller has already limited the
     * method to {@code GET} and {@code HEAD}.
     */
    static boolean isAnonymousDataLakeFilesystemRead(AzureRequest request) {
        if (!BlobServiceHandler.isDataLakeRequest(request)) {
            return false;
        }
        Map<String, String> query = request.queryParams();
        if (query.get("comp") != null) {
            return false;
        }
        if (query.get("action") != null) {
            return false;
        }
        return "filesystem".equals(query.get("resource"));
    }

    /**
     * The root path's status reads an anonymous caller makes on the Data Lake host at public access level
     * {@code blob} or {@code container}: {@code HEAD /{filesystem}/?action=getStatus} and
     * {@code ?action=getAccessControl}. Probed against Azure on 2026-12-12 at both levels: 200 at both. The root's
     * plain {@code HEAD /{filesystem}/} is not one of them: Azure answers it with 400 InvalidUri at both levels
     * (floci-io/floci-az#955), which the gate cannot produce, so it is refused. The form without the trailing slash
     * ({@code HEAD /{filesystem}?action=getStatus}) is treated the same; only the trailing-slash form was probed, so
     * that is an emulator choice. The caller has already limited the method to {@code GET} and {@code HEAD}.
     */
    static boolean isAnonymousDataLakeRootRead(AzureRequest request) {
        if (!BlobServiceHandler.isDataLakeRequest(request)) {
            return false;
        }
        Map<String, String> query = request.queryParams();
        if (query.get("comp") != null) {
            return false;
        }
        if (query.get("resource") != null) {
            return false;
        }
        if (!"HEAD".equalsIgnoreCase(request.method())) {
            return false;
        }
        String action = query.get("action");
        return "getStatus".equals(action) || "getAccessControl".equals(action);
    }

    /**
     * The blob reads an anonymous caller may make in a public container: Get Blob and Get Blob Properties (no
     * {@code comp}), Get Blob Metadata, and Get Block List for the committed list only, which is all Learn's Get Block
     * List page lets an anonymous request return. Tags and every other sub-resource stay refused.
     */
    private static Optional<Response> anonymousBlobReadRefusal(Map<String, String> query, Supplier<Response> refused) {
        String comp = query.get("comp");
        if (comp == null || "metadata".equals(comp)) {
            return Optional.empty();
        }
        if (!"blocklist".equals(comp)) {
            return Optional.of(refused.get());
        }
        String listType = query.get("blocklisttype");
        if (listType == null || "committed".equalsIgnoreCase(listType)) {
            return Optional.empty();
        }
        return Optional.of(refused.get());
    }

    /** What Azure and Azurite answer a request no credential authorizes. */
    static Response authorizationFailure() {
        return StorageAccessRefusal.authorizationFailure().toXml();
    }

    /**
     * What Azure answers an anonymous request it refuses: {@code 401}, from service version 2019-12-12, the first that
     * supports the bearer challenge. Learn's "Prevent anonymous read access" page gives the status; the Java SDK's
     * recorded tests give the code and message. An account whose {@code allowBlobPublicAccess} is false gets the same
     * answer, even for a container that kept a stored public level: a live probe against Azure on 2026-12-13.
     */
    Response noAuthenticationInformation(AzureRequest request) {
        return StorageAccessRefusal.noAuthenticationInformation(StorageChallenge.header(request, config)).toXml();
    }
}
