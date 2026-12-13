package io.floci.az.services.table;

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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * {@code parity-overrides.strict-storage-access} for the Table service: the credential check Azure makes before any
 * operation runs. A request passes with an account key signature (Shared Key, Shared Key Lite, or an account SAS
 * granting the Table service, the resource type and the operation's permission), a table service SAS whose signature, table and permissions cover the operation, or a Bearer token this
 * emulator's Entra issued for storage. Tables have no public access, so an anonymous request is always refused, with
 * Azure's {@code 401 NoAuthenticationInformation} and its Bearer challenge (live probe 2026-12-13).
 * Without the switch every request passes, as before. A service SAS's key range is checked by the handler with
 * {@link #keyRangeRefusal}, after the table lookup, except in a {@code $batch} where {@link #batchOperationRefusal}
 * checks it.
 */
@ApplicationScoped
public class TableAccessGate {

    /** What a Table request addresses, in the order {@link TableServiceHandler#handle} routes it. */
    enum Target {
        BATCH, SERVICE_PROPERTIES, TABLES_READ, TABLES_WRITE, UNSUPPORTED_TABLES_METHOD, ACL, ENTITY
    }

    /** The permissions a table service SAS can grant. */
    private static final String TABLE_SAS_PERMISSIONS = "raud";

    private final EmulatorConfig config;
    private final StorageAccountKeys keys;
    private final TokenValidator tokenValidator;

    @Inject
    public TableAccessGate(EmulatorConfig config, StorageAccountKeys keys, TokenValidator tokenValidator) {
        this.config = config;
        this.keys = keys;
        this.tokenValidator = tokenValidator;
    }

    /**
     * The refusal for a request that carries no credential the Table service accepts, or empty when it may go on.
     * Each operation of a {@code $batch} is checked on its own with {@link #batchOperationRefusal}.
     *
     * @param acl the stored access policies of a table in the request's account, empty when it has none
     */
    public Optional<StorageAccessRefusal> refusal(AzureRequest request,
                                                  Function<String, List<SignedIdentifiers.SignedIdentifier>> acl) {
        if (!config.strictStorageAccess()) {
            return Optional.empty();
        }
        AuthContext auth = request.authContext();
        if (auth == null || auth.type() == AuthType.ANONYMOUS) {
            return Optional.of(StorageAccessRefusal.noAuthenticationInformation(StorageChallenge.header(request, config)));
        }
        if (auth.type() == AuthType.SHARED_KEY) {
            return keySigned(auth);
        }
        if (auth.type() == AuthType.BEARER) {
            return bearerRefusal(request);
        }
        return sasRefusal(request, auth, acl);
    }

    /**
     * One operation of a {@code $batch} under a SAS. An account SAS must grant the operation's permission. A service
     * SAS must also name the operation's table and cover the entity's keys. Other credentials were checked on the
     * batch.
     */
    public Optional<StorageAccessRefusal> batchOperationRefusal(
            AzureRequest request, String table, String method, String pkRkPart, Map<String, Object> body,
            String ifMatch, Function<String, List<SignedIdentifiers.SignedIdentifier>> acl) {
        boolean insert = TableServiceHandler.isBatchInsert(method, pkRkPart);
        Optional<StorageSasToken> account = requestSas(request).filter(StorageSasToken::isAccountSas);
        if (account.isPresent() && !account.get().grantsAll(requiredPermissions(method, insert, ifMatch))) {
            return Optional.of(StorageAccessRefusal.permissionMismatch());
        }
        Optional<StorageSasToken> token = serviceSas(request);
        if (token.isEmpty()) {
            return Optional.empty();
        }
        String tableName = request.queryParams().get("tn");
        if (tableName == null || !tableName.equalsIgnoreCase(table)) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        Optional<StorageSasToken> effective = token.get().withStoredPolicyFrom(acl.apply(tableName));
        if (effective.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (!effective.get().grantsAll(requiredPermissions(method, insert, ifMatch))) {
            return Optional.of(StorageAccessRefusal.permissionMismatch());
        }
        TableServiceHandler.BatchKeys keys = TableServiceHandler.batchOperationKeys(method, pkRkPart, body);
        return keyRangeRefusal(request, Objects.requireNonNullElse(keys.partitionKey(), ""),
                Objects.requireNonNullElse(keys.rowKey(), ""));
    }

    /**
     * Whether the request's credential is a service SAS that limits the keys it reaches ({@code spk}, {@code srk},
     * {@code epk} or {@code erk}), so that {@link #keyRangeRefusal} can refuse some entity. False without the switch.
     */
    public boolean limitsKeyRange(AzureRequest request) {
        if (serviceSas(request).isEmpty()) {
            return false;
        }
        Map<String, String> query = request.queryParams();
        return Stream.of("spk", "srk", "epk", "erk").anyMatch(query::containsKey);
    }

    /**
     * {@code AuthorizationFailure} when the request's service SAS limits the partition and row keys it reaches
     * ({@code spk}, {@code srk}, {@code epk}, {@code erk}, all inclusive) and this entity is outside them.
     */
    public Optional<StorageAccessRefusal> keyRangeRefusal(AzureRequest request, String pk, String rk) {
        if (serviceSas(request).isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> query = request.queryParams();
        if (!atOrAfter(pk, rk, query.get("spk"), query.get("srk"))) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        if (!atOrBefore(pk, rk, query.get("epk"), query.get("erk"))) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        return Optional.empty();
    }

    /**
     * Whether a resource path names the Tables collection: {@code Tables}, {@code Tables/}, {@code Tables()} or
     * {@code Tables('name')}. A user table may start with "Tables", such as {@code TablesArchive}, and is not it.
     */
    static boolean isTablesCollection(String path) {
        if ("Tables".equals(path) || "Tables/".equals(path)) {
            return true;
        }
        return path.startsWith("Tables(");
    }

    static Target target(AzureRequest request) {
        String path = request.resourcePath();
        String method = request.method();
        Map<String, String> query = request.queryParams();
        if ("$batch".equals(path) && "POST".equalsIgnoreCase(method)) {
            return Target.BATCH;
        }
        boolean root = path.isEmpty() || "/".equals(path);
        if (root && "service".equals(query.get("restype")) && "properties".equals(query.get("comp"))) {
            return Target.SERVICE_PROPERTIES;
        }
        if (TableServiceHandler.isUnsupportedTablesMethod(path, method)) {
            return Target.UNSUPPORTED_TABLES_METHOD;
        }
        if (isTablesCollection(path)) {
            return "GET".equalsIgnoreCase(method) ? Target.TABLES_READ : Target.TABLES_WRITE;
        }
        if ("acl".equals(query.get("comp")) && !path.contains("(")) {
            return Target.ACL;
        }
        return Target.ENTITY;
    }

    /**
     * The permissions a table service SAS needs for an entity operation: query {@code r}, insert {@code a},
     * update or merge {@code u}, delete {@code d}. Without {@code If-Match} a replace or merge is an upsert (Insert
     * Or Replace, Insert Or Merge), which may create the entity and needs {@code a} and {@code u}.
     */
    static String requiredPermissions(String method, boolean insert, String ifMatch) {
        if ("GET".equalsIgnoreCase(method)) {
            return "r";
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return "d";
        }
        if (insert) {
            return "a";
        }
        if (ifMatch == null || ifMatch.isBlank()) {
            return "au";
        }
        return "u";
    }

    private static Optional<StorageAccessRefusal> keySigned(AuthContext auth) {
        if (auth.signingKey().isPresent()) {
            return Optional.empty();
        }
        return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
    }

    private Optional<StorageAccessRefusal> bearerRefusal(AzureRequest request) {
        Set<String> audiences = StorageAudiences.forRequest(request, config.cloud().defaultCloud(), CloudSuffix.TABLE);
        return tokenValidator.validate(request.headers().getHeaderString("Authorization"), audiences::contains)
                .map(rejection -> StorageAccessRefusal.invalidAuthenticationInfo(
                        rejection.message(), StorageChallenge.header(request, config)));
    }

    private Optional<StorageAccessRefusal> sasRefusal(AzureRequest request, AuthContext auth,
                                                      Function<String, List<SignedIdentifiers.SignedIdentifier>> acl) {
        if (!auth.isValid() || auth.storageSas().isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        StorageSasToken token = auth.storageSas().get();
        Optional<StorageAccessRefusal> wrongProtocol = StorageAccessRefusal.protocolRefusal(request, token);
        if (wrongProtocol.isPresent()) {
            return wrongProtocol;
        }
        Target target = target(request);
        if (token.isAccountSas()) {
            return accountSasRefusal(request, auth, token, target);
        }
        return serviceSasRefusal(request, token, target, acl);
    }

    /**
     * An account SAS: signed by one of the account's keys, granting the Table service ({@code ss}), the level the
     * request addresses ({@code srt}) and the operation's permission ({@code sp}) as Azure's account SAS table lists
     * it. The ACL operations are not in that table, and neither is a shape the service does not route: no account SAS
     * reaches them, whatever it grants. A {@code $batch} needs no permission of its own, only the Table service and the
     * object level; its operations are checked one by one in {@link #batchOperationRefusal}.
     */
    private static Optional<StorageAccessRefusal> accountSasRefusal(AzureRequest request, AuthContext auth,
                                                                    StorageSasToken token, Target target) {
        if (token.permissions() == null || token.expiryTime() == null) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (auth.signingKey().isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (target == Target.ACL) {
            // Learn's Get and Set Table ACL pages authorize with Microsoft Entra ID or Shared Key only; Azurite
            // refuses an account SAS there too.
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        if (target == Target.BATCH || target == Target.UNSUPPORTED_TABLES_METHOD) {
            // A batch's operations are checked one by one; a method /Tables does not take gets the handler's 405 or
            // 501 whatever the SAS grants (live probe 2026-12-13).
            return StorageAccessRefusal.accountScopeRefusal(token, 't', resourceType(target), sas -> true);
        }
        String[] permissions = accountPermissions(request, target);
        if (permissions.length == 0) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        return StorageAccessRefusal.accountScopeRefusal(token, 't', resourceType(target),
                sas -> sas.grantsAnyOf(permissions));
    }

    /**
     * The permission sets an account SAS may grant for the request, any one of which will do: Get and Set Table
     * Service Properties {@code r} and {@code w}, Query Tables {@code l}, Create Table {@code c} or {@code w},
     * Delete Table {@code d}, and the entity permissions of {@link #requiredPermissions}. The ACL operations are not in
     * Azure's table and no account SAS reaches them; a batch needs none of its own. {@link #accountSasRefusal} settles
     * both before it asks, so their empty lists are never read. For any other target an empty list is a shape the
     * service does not route, which {@link #accountSasRefusal} refuses rather than let
     * {@link StorageSasToken#grantsAnyOf} pass it.
     */
    static String[] accountPermissions(AzureRequest request, Target target) {
        String method = request.method();
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        return switch (target) {
            case BATCH, UNSUPPORTED_TABLES_METHOD -> new String[0];
            case TABLES_READ -> new String[] {"l"};
            case TABLES_WRITE -> tablesWritePermissions(method);
            case SERVICE_PROPERTIES -> new String[] {read ? "r" : "w"};
            case ACL -> new String[0];
            case ENTITY -> new String[] {entityPermissions(request, entityKeys(request.resourcePath()))};
        };
    }

    private static String[] tablesWritePermissions(String method) {
        if ("POST".equalsIgnoreCase(method)) {
            return new String[] {"c", "w"};
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return new String[] {"d"};
        }
        return new String[0];
    }

    /** The permissions an entity request needs, with its method override and {@code If-Match} applied. */
    private static String entityPermissions(AzureRequest request, String pkRkPart) {
        String method = TableServiceHandler.effectiveMethod(request.method(),
                request.headers().getHeaderString("X-HTTP-Method"));
        boolean insert = "POST".equalsIgnoreCase(method) && pkRkPart.isEmpty();
        return requiredPermissions(method, insert, request.headers().getHeaderString("If-Match"));
    }

    /** What is inside an entity path's parentheses ({@code PartitionKey='p',RowKey='r'}), or empty. */
    private static String entityKeys(String path) {
        int paren = path.indexOf('(');
        if (paren < 0) {
            return "";
        }
        return path.substring(paren + 1, Math.max(paren + 1, path.lastIndexOf(')')));
    }

    /**
     * The {@code srt} level Azure's account SAS operation table gives each target. Query Tables is container level
     * there (and in Azurite), although the {@code srt} description on the same page lists it as service level.
     */
    private static char resourceType(Target target) {
        return switch (target) {
            case SERVICE_PROPERTIES -> 's';
            case TABLES_READ, TABLES_WRITE, UNSUPPORTED_TABLES_METHOD, ACL -> 'c';
            case BATCH, ENTITY -> 'o';
        };
    }

    /**
     * A table service SAS reaches entities of the one table its {@code tn} names: never the service, the list of
     * tables, a table's creation or deletion, or its ACL.
     */
    private Optional<StorageAccessRefusal> serviceSasRefusal(
            AzureRequest request, StorageSasToken token, Target target,
            Function<String, List<SignedIdentifiers.SignedIdentifier>> acl) {
        if (rowKeyBoundWithoutPartitionKey(request.queryParams())) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (!StorageSasAuthorization.permissionsWithin(token.permissions(), TABLE_SAS_PERMISSIONS)) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        if (target != Target.ENTITY && target != Target.BATCH) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        String tableName = request.queryParams().get("tn");
        if (tableName == null || tableName.isBlank()) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        String path = request.resourcePath();
        int paren = path.indexOf('(');
        String table = paren < 0 ? path : path.substring(0, paren);
        if (target == Target.ENTITY && !tableName.equalsIgnoreCase(table)) {
            return Optional.of(StorageAccessRefusal.authorizationFailure());
        }
        Optional<StorageSasToken> effective = token.withStoredPolicyFrom(acl.apply(tableName));
        if (effective.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        Optional<StorageAccessRefusal> unauthenticated = signatureRefusal(request, token, effective.get(), tableName);
        if (unauthenticated.isPresent() || target == Target.BATCH) {
            return unauthenticated;
        }
        String pkRkPart = entityKeys(path);
        if (!effective.get().grantsAll(entityPermissions(request, pkRkPart))) {
            return Optional.of(StorageAccessRefusal.permissionMismatch());
        }
        // The key range is the handler's: Azure answers a point read outside it as a missing entity, and a write
        // outside it on a missing table as TableNotFound, so the range is checked after the table lookup.
        return Optional.empty();
    }

    /**
     * {@code token} is the SAS as the request carries it, which is what its signature covers; {@code effective} is
     * the same SAS with any stored access policy applied, which the time window is checked on.
     */
    private Optional<StorageAccessRefusal> signatureRefusal(AzureRequest request, StorageSasToken token,
                                                            StorageSasToken effective, String tableName) {
        Optional<StorageAccessRefusal> outOfTime = StorageAccessRefusal.timeWindowRefusal(effective);
        if (outOfTime.isPresent()) {
            return outOfTime;
        }
        Optional<ServiceSasLayout> layout = ServiceSasLayout.forVersion(token.version());
        if (layout.isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(Optional.empty()));
        }
        Map<String, String> query = request.queryParams();
        List<String> fields = new ArrayList<>(List.of(raw(query, "sp"), raw(query, "st"), raw(query, "se"),
                layout.get().canonicalResource("table", request.accountName(), tableName.toLowerCase(Locale.ROOT)),
                raw(query, "si")));
        fields.addAll(layout.get().ipAndProtocol(raw(query, "sip"), raw(query, "spr")));
        fields.addAll(List.of(raw(query, "sv"), raw(query, "spk"), raw(query, "srk"), raw(query, "epk"),
                raw(query, "erk")));
        String stringToSign = String.join("\n", fields);
        if (keys.signer(request.accountName(), stringToSign, token.signature()).isEmpty()) {
            return Optional.of(StorageAccessRefusal.authenticationFailed(
                    Optional.of(StorageSasAuthorization.signatureMismatch(stringToSign))));
        }
        return Optional.empty();
    }

    /** The request's table service SAS, when the switch is on and that is its credential. */
    private Optional<StorageSasToken> serviceSas(AzureRequest request) {
        return requestSas(request).filter(token -> !token.isAccountSas());
    }

    /** The request's SAS, account or service, when the switch is on and a SAS is its credential. */
    private Optional<StorageSasToken> requestSas(AzureRequest request) {
        if (!config.strictStorageAccess()) {
            return Optional.empty();
        }
        AuthContext auth = request.authContext();
        if (auth == null || auth.type() != AuthType.SAS) {
            return Optional.empty();
        }
        return auth.storageSas();
    }

    /**
     * Learn's service SAS page says {@code srk} must accompany {@code spk} and {@code erk} must accompany
     * {@code epk}. Azure answers a SAS that breaks this with 403 {@code AuthenticationFailed} for every operation
     * (probed live on 2026-12-13).
     */
    private static boolean rowKeyBoundWithoutPartitionKey(Map<String, String> query) {
        if (boundWithout(query, "srk", "spk")) {
            return true;
        }
        return boundWithout(query, "erk", "epk");
    }

    /** Whether the query sets the {@code rowKeyParam} bound but leaves out its {@code partitionKeyParam}. */
    private static boolean boundWithout(Map<String, String> query, String rowKeyParam, String partitionKeyParam) {
        if (raw(query, rowKeyParam).isEmpty()) {
            return false;
        }
        return raw(query, partitionKeyParam).isEmpty();
    }

    private static boolean atOrAfter(String pk, String rk, String startPk, String startRk) {
        if (startPk == null) {
            return true;
        }
        int compared = pk.compareTo(startPk);
        if (compared != 0) {
            return compared > 0;
        }
        return startRk == null || rk.compareTo(startRk) >= 0;
    }

    private static boolean atOrBefore(String pk, String rk, String endPk, String endRk) {
        if (endPk == null) {
            return true;
        }
        int compared = pk.compareTo(endPk);
        if (compared != 0) {
            return compared < 0;
        }
        return endRk == null || rk.compareTo(endRk) <= 0;
    }

    private static String raw(Map<String, String> query, String name) {
        String value = query.get(name);
        return value == null ? "" : value;
    }
}
