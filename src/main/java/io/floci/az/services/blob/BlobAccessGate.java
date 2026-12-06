package io.floci.az.services.blob;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AuthContext;
import io.floci.az.core.AuthType;
import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.auth.AuthenticationFailed;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.auth.StorageSasToken;
import io.floci.az.services.entra.TokenValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * {@code parity-overrides.strict-storage-access} for the Blob data plane: the credential check Azure makes before
 * any operation runs. A request passes with an account key signature (Shared Key, Shared Key Lite, account SAS), a
 * service or user delegation SAS whose signature matches, a Bearer token this emulator's Entra issued for storage, or
 * anonymously when the container's public access level allows the read. Permission checks of a SAS stay with each
 * operation; for an account SAS this gate also checks the few operations that have none of their own (service
 * properties, Lease Blob, Data Lake rename). Without the switch every request passes, as before.
 */
@ApplicationScoped
public class BlobAccessGate {

    /** {@code x-ms-blob-public-access} values: blob reads only, or blob reads plus container reads and listing. */
    static final Set<String> PUBLIC_ACCESS_LEVELS = Set.of("blob", "container");

    private final EmulatorConfig config;
    private final StorageSasAuthorization sasAuthorization;
    private final TokenValidator tokenValidator;

    @Inject
    public BlobAccessGate(EmulatorConfig config, StorageSasAuthorization sasAuthorization,
                          TokenValidator tokenValidator) {
        this.config = config;
        this.sasAuthorization = sasAuthorization;
        this.tokenValidator = tokenValidator;
    }

    /**
     * The refusal for a request that carries no credential the Blob service accepts, or empty when it may go on.
     *
     * @param path        the resource path after the account ({@code container/blob}, or empty at the service)
     * @param publicLevel the public access level of a container in this account, empty when private or missing
     */
    public Optional<Response> refusal(AzureRequest request, String path, Function<String, Optional<String>> publicLevel) {
        if (!config.strictStorageAccess()) {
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
            return bearerRefusal(request);
        }
        return anonymousRefusal(request, container, blob, publicLevel);
    }

    private Optional<Response> sasRefusal(AzureRequest request, AuthContext auth, String container, String blob) {
        Optional<StorageSasToken> token = auth.storageSas();
        if (token.isEmpty()) {
            return Optional.of(AuthenticationFailed.xml(Optional.empty()));
        }
        if (!token.get().isAccountSas() && container.isEmpty()) {
            // A service SAS names a container or blob; nothing at the service level is reachable with one.
            return Optional.of(authorizationFailure());
        }
        String scope = container.isEmpty() ? null : container;
        Optional<Response> unauthenticated = sasAuthorization.authenticate(request, scope, blob, token.get());
        if (unauthenticated.isPresent() || !token.get().isAccountSas()) {
            return unauthenticated;
        }
        String[] permissions = uncheckedOperationPermissions(request, container, blob);
        if (permissions.length == 0) {
            return Optional.empty();
        }
        return sasAuthorization.authorizeAccountSas(request, scope, blob, token.get(), permissions);
    }

    /**
     * The account SAS permissions, any one of which will do, for the operations that have no permission check of
     * their own: Get and Set Blob Service Properties ({@code r}, {@code w}), Lease Blob ({@code w} or {@code d}) and
     * a Data Lake rename, which writes the new path and removes the old one (create or write, and delete). Empty for
     * every other operation, which checks its permission where it runs.
     */
    static String[] uncheckedOperationPermissions(AzureRequest request, String container, String blob) {
        String method = request.method();
        Map<String, String> query = request.queryParams();
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        boolean serviceProperties = "service".equals(query.get("restype")) && "properties".equals(query.get("comp"));
        if (container.isEmpty() && serviceProperties) {
            return new String[] {read ? "r" : "w"};
        }
        if (blob == null || !"PUT".equalsIgnoreCase(method)) {
            return new String[0];
        }
        boolean rename = request.headers().getHeaderString("x-ms-rename-source") != null;
        if (rename && BlobServiceHandler.isDataLakeRequest(request)) {
            return new String[] {"cd", "wd"};
        }
        if ("lease".equals(query.get("comp"))) {
            return new String[] {"w", "d"};
        }
        return new String[0];
    }

    private Optional<Response> bearerRefusal(AzureRequest request) {
        String account = request.accountName() == null ? "" : request.accountName().toLowerCase(Locale.ROOT);
        Set<String> audiences = Set.of("https://storage.azure.com", "https://storage.azure.com/",
                "https://" + account + ".blob.core.windows.net", "https://" + account + ".blob.core.windows.net/",
                "https://" + account + ".dfs.core.windows.net", "https://" + account + ".dfs.core.windows.net/");
        return tokenValidator.validate(request.headers().getHeaderString("Authorization"), audiences::contains)
                .map(rejection -> new AzureErrorResponse("InvalidAuthenticationInfo", rejection.message())
                        .toXmlResponse(Response.Status.UNAUTHORIZED.getStatusCode()));
    }

    /**
     * Azure lets an anonymous caller read a blob in a container whose level is {@code blob} or {@code container},
     * and read the container's properties or list its blobs only at {@code container}. Everything else, including
     * any write and any sub-resource ({@code comp}) of a blob, is refused.
     */
    private static Optional<Response> anonymousRefusal(AzureRequest request, String container, String blob,
                                                       Function<String, Optional<String>> publicLevel) {
        if (!"GET".equalsIgnoreCase(request.method()) && !"HEAD".equalsIgnoreCase(request.method())) {
            return Optional.of(authorizationFailure());
        }
        if (container.isEmpty()) {
            return Optional.of(authorizationFailure());
        }
        Optional<String> level = publicLevel.apply(container);
        if (level.isEmpty()) {
            return Optional.of(authorizationFailure());
        }
        Map<String, String> query = request.queryParams();
        if (blob != null) {
            return query.get("comp") == null ? Optional.empty() : Optional.of(authorizationFailure());
        }
        if (!"container".equals(level.get()) || !"container".equals(query.get("restype"))) {
            return Optional.of(authorizationFailure());
        }
        String comp = query.get("comp");
        if (comp == null || "list".equals(comp)) {
            return Optional.empty();
        }
        return Optional.of(authorizationFailure());
    }

    /** What Azure and Azurite answer a request no credential authorizes. */
    static Response authorizationFailure() {
        return new AzureErrorResponse("AuthorizationFailure", "This request is not authorized to perform this operation.")
                .toXmlResponse(Response.Status.FORBIDDEN.getStatusCode());
    }
}
