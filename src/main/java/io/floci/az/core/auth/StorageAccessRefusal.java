package io.floci.az.core.auth;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Why a storage request was refused before its operation ran, independent of the service's error format: Queue
 * answers it as XML, Table as OData JSON.
 *
 * @param detail for {@code AuthenticationFailed}, Azure's {@code AuthenticationErrorDetail} (XML only)
 * @param challenge the {@code WWW-Authenticate} value a {@code 401} carries, see {@link StorageChallenge}
 */
public record StorageAccessRefusal(
        int status, String code, String message, Optional<String> detail, Optional<String> challenge) {

    private static final String AUTHENTICATION_FAILED = "AuthenticationFailed";

    /**
     * No credential authorizes the request: an anonymous Table request, an anonymous Blob request on an account that
     * disallows public access, or a service SAS where none is accepted. Queue answers an anonymous request
     * {@code AuthenticationFailed}, as Azurite does.
     */
    public static StorageAccessRefusal authorizationFailure() {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), "AuthorizationFailure",
                "This request is not authorized to perform this operation.", Optional.empty(), Optional.empty());
    }

    /**
     * An anonymous Blob request refused on an account that allows public access: a write, a private container, or a
     * read the container's level does not cover. Azure answers it {@code 401} from service version 2019-12-12.
     */
    public static StorageAccessRefusal noAuthenticationInformation(String challenge) {
        return new StorageAccessRefusal(Response.Status.UNAUTHORIZED.getStatusCode(), "NoAuthenticationInformation",
                "Server failed to authenticate the request. Please refer to the information in the www-authenticate "
                        + "header.", Optional.empty(), Optional.of(challenge));
    }

    /** The credential could not be verified: a key or SAS signature no account key made, or a SAS out of time. */
    public static StorageAccessRefusal authenticationFailed(Optional<String> detail) {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), AUTHENTICATION_FAILED,
                "Server failed to authenticate the request.", detail, Optional.empty());
    }

    /** A SAS that does not grant the permission, service or resource type the operation needs. */
    public static StorageAccessRefusal mismatch(String code, String what) {
        return new StorageAccessRefusal(Response.Status.FORBIDDEN.getStatusCode(), code,
                "This request is not authorized to perform this operation using this " + what + ".",
                Optional.empty(), Optional.empty());
    }

    /** The SAS does not grant the operation's permission. */
    public static StorageAccessRefusal permissionMismatch() {
        return mismatch("AuthorizationPermissionMismatch", "permission");
    }

    /**
     * A SAS presented over a protocol its {@code spr} does not admit: one signed for HTTPS only, over plain HTTP.
     * The scheme is the one {@link RequestUrls#resolveScheme} reads, so a request a TLS-terminating proxy forwards
     * with {@code X-Forwarded-Proto: https} counts as HTTPS. An {@code spr} value Learn does not permit, such as
     * {@code http}, is not a protocol mismatch but an unverifiable SAS: {@code 403 AuthenticationFailed}.
     */
    public static Optional<StorageAccessRefusal> protocolRefusal(AzureRequest request, StorageSasToken token) {
        if (!token.hasPermittedProtocol()) {
            return Optional.of(authenticationFailed(Optional.empty()));
        }
        if (token.allowsScheme(RequestUrls.resolveScheme(request))) {
            return Optional.empty();
        }
        return Optional.of(mismatch("AuthorizationProtocolMismatch", "protocol"));
    }

    /**
     * {@code AuthenticationFailed} for a service SAS that, with any stored access policy applied, has no permissions
     * or no expiry, or is used outside its start and expiry time.
     */
    public static Optional<StorageAccessRefusal> timeWindowRefusal(StorageSasToken effective) {
        if (effective.permissions() == null || effective.expiryTime() == null) {
            return Optional.of(authenticationFailed(Optional.empty()));
        }
        if (!effective.isValidAt(Instant.now())) {
            return Optional.of(authenticationFailed(Optional.empty()));
        }
        return Optional.empty();
    }

    /** An account SAS that does not grant {@code service}; resource types and permissions are not looked at. */
    public static Optional<StorageAccessRefusal> accountServiceRefusal(StorageSasToken token, char service) {
        if (token.services().indexOf(service) < 0) {
            return Optional.of(mismatch("AuthorizationServiceMismatch", "service"));
        }
        return Optional.empty();
    }

    /**
     * The checks an account SAS meets after its signature, in Azure's order: it grants the service ({@code ss}),
     * then the level the request addresses ({@code srt}), then the operation's permission ({@code sp}).
     */
    public static Optional<StorageAccessRefusal> accountScopeRefusal(
            StorageSasToken token, char service, char resourceType, Predicate<StorageSasToken> allowed) {
        if (token.services().indexOf(service) < 0) {
            return Optional.of(mismatch("AuthorizationServiceMismatch", "service"));
        }
        if (token.resourceTypes().indexOf(resourceType) < 0) {
            return Optional.of(mismatch("AuthorizationResourceTypeMismatch", "resource type"));
        }
        if (!allowed.test(token)) {
            return Optional.of(permissionMismatch());
        }
        return Optional.empty();
    }

    /** A Bearer token this emulator's Entra did not issue for storage, or one out of its lifetime. */
    public static StorageAccessRefusal invalidAuthenticationInfo(String message, String challenge) {
        return new StorageAccessRefusal(Response.Status.UNAUTHORIZED.getStatusCode(), "InvalidAuthenticationInfo",
                message, Optional.empty(), Optional.of(challenge));
    }

    /** The Blob and Queue services' XML error. */
    public Response toXml() {
        if (AUTHENTICATION_FAILED.equals(code)) {
            return AuthenticationFailed.xml(detail);
        }
        return withChallenge(new AzureErrorResponse(code, message).toXmlResponse(status));
    }

    /** The Table service's OData JSON error. */
    public Response toOData() {
        if (AUTHENTICATION_FAILED.equals(code)) {
            return AuthenticationFailed.odata();
        }
        return withChallenge(new AzureErrorResponse(code, message).toODataResponse(status));
    }

    private Response withChallenge(Response response) {
        if (challenge.isEmpty()) {
            return response;
        }
        return Response.fromResponse(response).header(HttpHeaders.WWW_AUTHENTICATE, challenge.get()).build();
    }
}
