package io.floci.az.services.queue;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AuthContext;
import io.floci.az.core.AuthType;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.auth.ServiceSasLayout;
import io.floci.az.core.auth.StorageAccessRefusal;
import io.floci.az.core.auth.StorageAccountKeys;
import io.floci.az.core.auth.StorageAudiences;
import io.floci.az.core.auth.StorageChallenge;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.auth.StorageSasToken;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.entra.TokenValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * {@code parity-overrides.strict-storage-access} for the Queue service: the credential check Azure makes before any
 * operation runs. A request passes with an account key signature (Shared Key, Shared Key Lite, account SAS granting
 * the Queue service, the resource type and the operation's permission), a service SAS for the queue whose signature matches and whose
 * permissions cover the operation, or a Bearer token this emulator's Entra issued for storage. Queues have no public
 * access, so an anonymous request is always refused, with Azure's {@code 401 NoAuthenticationInformation} and its
 * Bearer challenge (live probe 2026-12-13). Without the switch every request passes, as before.
 */
@ApplicationScoped
public class QueueAccessGate {

    private static final String SHARED_KEY_MISMATCH =
            "The MAC signature found in the HTTP request is not the same as any computed signature.";

    /** The permissions a queue service SAS can grant. */
    private static final String QUEUE_SAS_PERMISSIONS = "raup";

    /** The service SAS permission of an operation no service SAS reaches. */
    private static final char NO_SERVICE_SAS = 0;

    /**
     * What a request does, as far as access goes: the account SAS resource type it addresses ({@code s}, {@code c}
     * or {@code o}), the service SAS permission it needs, or {@link #NO_SERVICE_SAS} when no service SAS reaches it,
     * and the account SAS permissions that grant it (any one of them; none when no account SAS reaches it: the ACL
     * operations and the shapes the service does not route).
     */
    enum Operation {
        LIST_QUEUES('s', NO_SERVICE_SAS, "l"),
        SERVICE_READ('s', NO_SERVICE_SAS, "r"),
        SERVICE_WRITE('s', NO_SERVICE_SAS, "w"),
        GET_SERVICE_STATS('s', NO_SERVICE_SAS, "r"),
        SERVICE_OTHER('s', NO_SERVICE_SAS),
        SERVICE_UNKNOWN_COMP('s', NO_SERVICE_SAS),
        SERVICE_NO_OPERATION('s', NO_SERVICE_SAS),
        CREATE_QUEUE('c', NO_SERVICE_SAS, "c", "w"),
        DELETE_QUEUE('c', NO_SERVICE_SAS, "d"),
        SET_QUEUE_METADATA('c', NO_SERVICE_SAS, "w"),
        GET_QUEUE_ACL('c', NO_SERVICE_SAS),
        SET_QUEUE_ACL('c', NO_SERVICE_SAS),
        QUEUE_READ('c', 'r', "r"),
        QUEUE_OTHER('c', NO_SERVICE_SAS),
        QUEUE_UNKNOWN_COMP('c', NO_SERVICE_SAS),
        QUEUE_UNSUPPORTED_VERB('c', NO_SERVICE_SAS),
        PEEK_MESSAGES('o', 'r', "r"),
        PUT_MESSAGE('o', 'a', "a"),
        UPDATE_MESSAGE('o', 'u', "u"),
        GET_MESSAGES('o', 'p', "p"),
        DELETE_MESSAGE('o', 'p', "p"),
        CLEAR_MESSAGES('o', NO_SERVICE_SAS, "d"),
        MESSAGES_UNSUPPORTED_VERB('o', NO_SERVICE_SAS),
        INVALID_PATH('o', NO_SERVICE_SAS),
        MESSAGES_OTHER('o', NO_SERVICE_SAS);

        private final char resourceType;
        private final char permission;
        private final String[] accountPermissions;

        Operation(char resourceType, char permission, String... accountPermissions) {
            this.resourceType = resourceType;
            this.permission = permission;
            this.accountPermissions = accountPermissions;
        }

        /** Whether an account SAS grants one of the permission sets this operation accepts. */
        boolean allowedByAccountSas(StorageSasToken token) {
            return token.grantsAnyOf(accountPermissions);
        }

        char resourceType() {
            return resourceType;
        }

        /**
         * Whether any account SAS reaches this operation. Get and Set Queue ACL do not: Learn authorizes them with
         * Microsoft Entra ID or Shared Key only. Nor does a shape the service does not route: floci-az maps no
         * permission to it.
         */
        boolean reachableByAccountSas() {
            return accountPermissions.length > 0;
        }

        /** Get or Set Queue ACL: an account SAS that reaches the Queue service and the queue level lacks permission. */
        boolean isAcl() {
            return this == GET_QUEUE_ACL || this == SET_QUEUE_ACL;
        }

        /**
         * A request that matches no Queue operation, which the handler answers {@code 400} or {@code 405}: an unknown
         * {@code comp}, no {@code comp} at the service, a verb a queue or its messages do not take, or a path under a
         * queue other than {@code /messages}.
         */
        boolean matchesNoOperation() {
            return switch (this) {
                case SERVICE_UNKNOWN_COMP, SERVICE_NO_OPERATION, QUEUE_UNKNOWN_COMP, QUEUE_UNSUPPORTED_VERB,
                        MESSAGES_UNSUPPORTED_VERB, INVALID_PATH -> true;
                default -> false;
            };
        }

        /**
         * A request that matches no operation, or Get Queue Service Stats, which the primary refuses: Azure answers an
         * unknown {@code comp} and the stats request {@code 400} whatever resource types and permissions an account
         * SAS grants, once it grants the Queue service (live probe 2026-12-13). The other requests that match no
         * operation were probed only with an account SAS granting every resource type and permission (2026-12-15);
         * floci-az answers them like an unknown {@code comp}.
         */
        boolean answeredWhateverTheAccountSasGrants() {
            return matchesNoOperation() || this == GET_SERVICE_STATS;
        }

        boolean reachableByServiceSas() {
            return permission != NO_SERVICE_SAS;
        }

        char permission() {
            return permission;
        }
    }

    private final EmulatorConfig config;
    private final StorageAccountKeys keys;
    private final TokenValidator tokenValidator;

    @Inject
    public QueueAccessGate(EmulatorConfig config, StorageAccountKeys keys, TokenValidator tokenValidator) {
        this.config = config;
        this.keys = keys;
        this.tokenValidator = tokenValidator;
    }

    /**
     * The refusal for a request that carries no credential the Queue service accepts, or empty when it may go on.
     *
     * @param storedPolicies the stored access policies of a queue in this account, empty when the queue is missing
     */
    public Optional<StorageAccessRefusal> refusal(
            AzureRequest request, Function<String, Optional<List<SignedIdentifiers.SignedIdentifier>>> storedPolicies) {
        if (!config.strictStorageAccess()) {
            return Optional.empty();
        }
        AuthContext auth = request.authContext();
        if (auth == null || auth.type() == AuthType.ANONYMOUS) {
            return Optional.of(StorageAccessRefusal.noAuthenticationInformation(StorageChallenge.header(request, config)));
        }
        if (!auth.isValid()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(auth.failureDetail()));
        }
        if (auth.type() == AuthType.SHARED_KEY) {
            return keyRefusal(auth, Optional.of(SHARED_KEY_MISMATCH));
        }
        if (auth.type() == AuthType.BEARER) {
            return bearerRefusal(request);
        }
        return sasRefusal(request, auth, storedPolicies);
    }

    private static Optional<StorageAccessRefusal> keyRefusal(AuthContext auth, Optional<String> detail) {
        if (auth.signingKey().isPresent()) {
            return Optional.empty();
        }
        return Optional.of(StorageAccessRefusal.authenticationFailed(detail));
    }

    private Optional<StorageAccessRefusal> bearerRefusal(AzureRequest request) {
        Set<String> audiences = StorageAudiences.forRequest(request, config.cloud().defaultCloud(), CloudSuffix.QUEUE);
        return tokenValidator.validate(request.headers().getHeaderString("Authorization"), audiences::contains)
                .map(rejection -> StorageAccessRefusal.invalidAuthenticationInfo(
                        rejection.message(), StorageChallenge.header(request, config)));
    }

    private Optional<StorageAccessRefusal> sasRefusal(
            AzureRequest request, AuthContext auth,
            Function<String, Optional<List<SignedIdentifiers.SignedIdentifier>>> storedPolicies) {
        Optional<StorageSasToken> token = auth.storageSas();
        if (token.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        Optional<StorageAccessRefusal> wrongProtocol = StorageAccessRefusal.protocolRefusal(request, token.get());
        if (wrongProtocol.isPresent()) {
            return wrongProtocol;
        }
        String[] parts = pathParts(request);
        Operation operation = operation(request.method(), parts, request.queryParams());
        if (token.get().isAccountSas()) {
            return accountSasRefusal(auth, token.get(), operation);
        }
        return serviceSasRefusal(request, token.get(), parts[0], operation, storedPolicies);
    }

    /**
     * An account SAS: signed by one of the account's keys, then granting the Queue service ({@code ss}) and the
     * level the request addresses ({@code srt}), then the operation's permission ({@code sp}) as Azure's account SAS
     * table lists it. The ACL operations are not in that table: Learn's Get and Set Queue ACL pages authorize them with
     * Microsoft Entra ID or Shared Key only, and Azure answers an account SAS there, whatever it grants, with
     * {@code AuthorizationPermissionMismatch} (live probe 2026-12-13). A request that matches no operation and Get
     * Queue Service Stats need only the Queue service and go on to the handler's {@code 400} or {@code 405}. Any other
     * shape the service does not route gets {@code AuthorizationFailure}.
     */
    private static Optional<StorageAccessRefusal> accountSasRefusal(
            AuthContext auth, StorageSasToken token, Operation operation) {
        if (token.permissions() == null || token.expiryTime() == null) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        Optional<StorageAccessRefusal> unsigned = keyRefusal(auth, Optional.empty());
        if (unsigned.isPresent()) {
            return unsigned;
        }
        if (operation.isAcl()) {
            return StorageAccessRefusal.accountScopeRefusal(token, 'q', operation.resourceType(), any -> false);
        }
        if (operation.answeredWhateverTheAccountSasGrants()) {
            return StorageAccessRefusal.accountServiceRefusal(token, 'q');
        }
        if (!operation.reachableByAccountSas()) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        return StorageAccessRefusal.accountScopeRefusal(token, 'q', operation.resourceType(),
                operation::allowedByAccountSas);
    }

    /**
     * A service SAS names one queue and reaches only its properties and messages. Its signature covers the fields
     * as the SAS carries them; the time window and permissions come from the SAS merged with the stored access
     * policy its {@code si} names. A permission letter a queue SAS does not take ({@code raup} are the only ones), and
     * a SAS presented at the service, whose resource it cannot be signed for, fail authentication (live probe
     * 2026-12-13).
     */
    private Optional<StorageAccessRefusal> serviceSasRefusal(
            AzureRequest request, StorageSasToken presented, String queue, Operation operation,
            Function<String, Optional<List<SignedIdentifiers.SignedIdentifier>>> storedPolicies) {
        if (!StorageSasAuthorization.permissionsWithin(presented.permissions(), QUEUE_SAS_PERMISSIONS)) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (queue.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        // An unknown comp on the SAS's own queue goes on to the handler's 400, whatever the SAS grants; on another
        // queue the signature does not match (live probe 2026-12-13). Not probed with a service SAS, the other
        // requests that match no operation are treated the same way.
        if (!operation.reachableByServiceSas() && !operation.matchesNoOperation()) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        Optional<StorageSasToken> effective =
                presented.withStoredPolicyFrom(storedPolicies.apply(queue).orElse(List.of()));
        if (effective.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        Optional<StorageAccessRefusal> outOfTime = StorageAccessRefusal.timeWindowRefusal(effective.get());
        if (outOfTime.isPresent()) {
            return outOfTime;
        }
        Optional<ServiceSasLayout> layout = ServiceSasLayout.forVersion(presented.version());
        if (layout.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        List<String> fields = new ArrayList<>(List.of(value(presented.permissions()),
                value(presented.startTime()), value(presented.expiryTime()),
                layout.get().canonicalResource("queue", request.accountName(), queue),
                value(presented.identifier())));
        fields.addAll(layout.get().ipAndProtocol(value(presented.ipRange()), value(presented.protocol())));
        fields.add(value(presented.version()));
        String stringToSign = String.join("\n", fields);
        if (keys.signer(request.accountName(), stringToSign, presented.signature()).isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(
                    Optional.of(StorageSasAuthorization.signatureMismatch(stringToSign))));
        }
        if (operation.matchesNoOperation()) {
            return Optional.empty();
        }
        if (!effective.get().hasPermission(operation.permission())) {
            return Optional.of(StorageAccessRefusal.permissionMismatch());
        }
        return Optional.empty();
    }

    /** The queue and what follows it ({@code messages}, a message id), or one empty part at the service. */
    private static String[] pathParts(AzureRequest request) {
        String path = request.resourcePath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return new String[] {""};
        }
        return path.split("/");
    }

    /** Mirrors the routing of {@link QueueServiceHandler#handle}. */
    static Operation operation(String method, String[] parts, Map<String, String> query) {
        if (parts[0].isEmpty()) {
            return serviceOperation(method, query);
        }
        if (parts.length == 1) {
            return queueOperation(method, query);
        }
        if (!"messages".equals(parts[1])) {
            return Operation.INVALID_PATH;
        }
        return messageOperation(method, parts.length > 2, query);
    }

    private static Operation serviceOperation(String method, Map<String, String> query) {
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        if ("GET".equalsIgnoreCase(method) && "list".equals(query.get("comp"))) {
            return Operation.LIST_QUEUES;
        }
        if (QueueServiceHandler.isGetServiceStats(method, query)) {
            return Operation.GET_SERVICE_STATS;
        }
        if (QueueServiceHandler.hasUnknownServiceComp(query)) {
            return Operation.SERVICE_UNKNOWN_COMP;
        }
        if (QueueServiceHandler.namesNoServiceOperation(query)) {
            return Operation.SERVICE_NO_OPERATION;
        }
        if (!"properties".equals(query.get("comp"))) {
            return Operation.SERVICE_OTHER;
        }
        if (read) {
            return Operation.SERVICE_READ;
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return Operation.SERVICE_WRITE;
        }
        return Operation.SERVICE_OTHER;
    }

    private static Operation queueOperation(String method, Map<String, String> query) {
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        if (QueueServiceHandler.hasUnknownQueueComp(query)) {
            return Operation.QUEUE_UNKNOWN_COMP;
        }
        if (QueueServiceHandler.isUnsupportedQueueVerb(method, query)) {
            return Operation.QUEUE_UNSUPPORTED_VERB;
        }
        if ("acl".equals(query.get("comp")) && read) {
            return Operation.GET_QUEUE_ACL;
        }
        if ("acl".equals(query.get("comp"))) {
            return Operation.SET_QUEUE_ACL;
        }
        if ("PUT".equalsIgnoreCase(method) && "metadata".equals(query.get("comp"))) {
            return Operation.SET_QUEUE_METADATA;
        }
        if (read) {
            return Operation.QUEUE_READ;
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return Operation.CREATE_QUEUE;
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return Operation.DELETE_QUEUE;
        }
        return Operation.QUEUE_OTHER;
    }

    private static Operation messageOperation(String method, boolean hasMessageId, Map<String, String> query) {
        if (QueueServiceHandler.isUnsupportedMessagesVerb(method, hasMessageId)) {
            return Operation.MESSAGES_UNSUPPORTED_VERB;
        }
        if ("POST".equalsIgnoreCase(method)) {
            return Operation.PUT_MESSAGE;
        }
        if ("GET".equalsIgnoreCase(method) && "true".equals(query.get("peekonly"))) {
            return Operation.PEEK_MESSAGES;
        }
        if ("GET".equalsIgnoreCase(method)) {
            return Operation.GET_MESSAGES;
        }
        if ("PUT".equalsIgnoreCase(method) && hasMessageId) {
            return Operation.UPDATE_MESSAGE;
        }
        if ("DELETE".equalsIgnoreCase(method) && hasMessageId) {
            return Operation.DELETE_MESSAGE;
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return Operation.CLEAR_MESSAGES;
        }
        return Operation.MESSAGES_OTHER;
    }

    private static String value(String field) {
        return field == null ? "" : field;
    }
}
