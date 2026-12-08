package io.floci.az.core.auth;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import jakarta.ws.rs.core.Response;

import java.util.Optional;

/**
 * Why a storage request was refused before its operation ran, independent of the service's error format: Queue
 * answers it as XML, Table as OData JSON.
 *
 * @param detail for {@code AuthenticationFailed}, Azure's {@code AuthenticationErrorDetail} (XML only)
 */
public record StorageAccessRefusal(int status, String code, String message, Optional<String> detail) {

    private static final String AUTHENTICATION_FAILED = "AuthenticationFailed";

    /**
     * No credential authorizes the request: an anonymous Blob or Table request, or a service SAS where none is
     * accepted. Queue answers an anonymous request {@code AuthenticationFailed}, as Azurite does.
     */
    public static StorageAccessRefusal authorizationFailure() {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), "AuthorizationFailure",
                "This request is not authorized to perform this operation.", Optional.empty());
    }

    /** The credential could not be verified: a key or SAS signature no account key made, or a SAS out of time. */
    public static StorageAccessRefusal authenticationFailed(Optional<String> detail) {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), AUTHENTICATION_FAILED,
                "Server failed to authenticate the request.", detail);
    }

    /** A SAS that does not grant the permission, service or resource type the operation needs. */
    public static StorageAccessRefusal mismatch(String code, String what) {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), code,
                "This request is not authorized to perform this operation using this " + what + ".",
                Optional.empty());
    }

    /** The SAS does not grant the operation's permission. */
    public static StorageAccessRefusal permissionMismatch() {
        return mismatch("AuthorizationPermissionMismatch", "permission");
    }

    /**
     * A SAS presented over a protocol its {@code spr} does not admit: one signed for HTTPS only, over plain HTTP.
     * The scheme is the one {@link RequestUrls#resolveScheme} reads, so a request a TLS-terminating proxy forwards
     * with {@code X-Forwarded-Proto: https} counts as HTTPS.
     */
    public static Optional<StorageAccessRefusal> protocolRefusal(AzureRequest request, StorageSasToken token) {
        if (token.allowsScheme(RequestUrls.resolveScheme(request))) {
            return Optional.empty();
        }
        return Optional.of(mismatch("AuthorizationProtocolMismatch", "protocol"));
    }

    /** A Bearer token this emulator's Entra did not issue for storage, or one out of its lifetime. */
    public static StorageAccessRefusal invalidAuthenticationInfo(String message) {
        return new StorageAccessRefusal(Response.Status.UNAUTHORIZED.getStatusCode(), "InvalidAuthenticationInfo",
                message, Optional.empty());
    }

    /** The Blob and Queue services' XML error. */
    public Response toXml() {
        if (AUTHENTICATION_FAILED.equals(code)) {
            return AuthenticationFailed.xml(detail);
        }
        return new AzureErrorResponse(code, message).toXmlResponse(status);
    }

    /** The Table service's OData JSON error. */
    public Response toOData() {
        if (AUTHENTICATION_FAILED.equals(code)) {
            return AuthenticationFailed.odata();
        }
        return new AzureErrorResponse(code, message).toODataResponse(status);
    }
}
