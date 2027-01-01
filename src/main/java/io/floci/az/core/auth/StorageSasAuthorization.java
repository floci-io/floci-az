package io.floci.az.core.auth;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

@ApplicationScoped
public class StorageSasAuthorization {

    private static final String HMAC_SHA256 = "HmacSHA256";

    private final UserDelegationKeyMaterial keyMaterial;
    private final StorageAccountKeys keys;
    private final StoredAccessPolicies policies;

    @Inject
    public StorageSasAuthorization(UserDelegationKeyMaterial keyMaterial, StorageAccountKeys keys,
                                   StoredAccessPolicies policies) {
        this.keyMaterial = keyMaterial;
        this.keys = keys;
        this.policies = policies;
    }

    /** The {@code AuthenticationErrorDetail} of a SAS no key signed: the string the service signed. */
    public static String signatureMismatch(String stringToSign) {
        return "Signature did not match. String to sign used was " + stringToSign;
    }

    /**
     * Whether every letter of a SAS's {@code sp} is one that kind of SAS takes. Azure refuses a queue or table service
     * SAS with any other letter as {@code 403 AuthenticationFailed} (live probe 2026-12-13). An absent {@code sp}, left
     * to a stored access policy, passes.
     */
    public static boolean permissionsWithin(String permissions, String allowed) {
        if (permissions == null) {
            return true;
        }
        return permissions.chars().allMatch(letter -> allowed.indexOf(letter) >= 0);
    }

    public Optional<Response> authorizeRead(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.READ);
    }

    public Optional<Response> authorizeList(AzureRequest request, String container, StorageSasToken token) {
        return authorize(request, container, null, token, Operation.LIST);
    }

    public Optional<Response> authorizeList(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.LIST);
    }

    public Optional<Response> authorizeCreate(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.CREATE);
    }

    public Optional<Response> authorizeWrite(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.WRITE);
    }

    public Optional<Response> authorizeDelete(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.DELETE);
    }

    /** Delete Blob on a version: the Delete version ({@code x}) permission. */
    public Optional<Response> authorizeDeleteVersion(
            AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.DELETE_VERSION);
    }

    /** Delete Blob with {@code deletetype=permanent}: the Permanent delete ({@code y}) permission. */
    public Optional<Response> authorizePermanentDelete(
            AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.PERMANENT_DELETE);
    }

    public Optional<Response> authorizeAppend(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.APPEND);
    }

    /** Get and Set Blob Tags: the Tags ({@code t}) permission. */
    public Optional<Response> authorizeTags(AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.TAGS);
    }

    /** Find Blobs by Tags: the Filter ({@code f}) permission. */
    public Optional<Response> authorizeFilter(AzureRequest request, String container, StorageSasToken token) {
        return authorize(request, container, null, token, Operation.FILTER);
    }

    /**
     * Whether Delete ({@code d}) breaks a lease on a request with this SAS: from version 2017-07-29 on, for a service,
     * user delegation and account SAS alike (Create a service SAS and Create an account SAS, footnote 1). The version
     * is the request's {@code x-ms-version}, or the SAS's {@code sv} when it sends none
     * ({@link StorageServiceVersion#forSas}).
     */
    public static boolean deleteBreaksLease(AzureRequest request, StorageSasToken token) {
        String version = StorageServiceVersion.forSas(request, token);
        return version != null && version.compareTo("2017-07-29") >= 0;
    }

    /**
     * Lease Blob with a SAS: Write ({@code w}) leases a blob, and since version 2017-07-29 Delete ({@code d}) also
     * breaks one (Create a service SAS, permissions for a blob; {@link #deleteBreaksLease} for which version counts).
     * Data Lake Lease Path sends an account SAS here too.
     */
    public Optional<Response> authorizeLease(
            AzureRequest request, String container, String path, StorageSasToken token, boolean breakLease) {
        if (!breakLease) {
            return authorize(request, container, path, token, Operation.LEASE);
        }
        if (!deleteBreaksLease(request, token)) {
            return authorize(request, container, path, token, Operation.LEASE);
        }
        return authorize(request, container, path, token, Operation.LEASE_BREAK);
    }

    /**
     * The destination of a Data Lake rename with a service or user delegation SAS: Move ({@code m}, version 2020-02-10
     * and later) or Write ({@code w}). Learn's Move-AzDataLakeGen2Item renames with a container SAS of read, write and
     * delete, and Hadoop ABFS with {@code racwdl}, so the permissions from before Move still rename.
     */
    public Optional<Response> authorizeRenameDestination(
            AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.RENAME_DESTINATION);
    }

    /**
     * The source of a Data Lake rename with a service or user delegation SAS: Move ({@code m}, version 2020-02-10 and
     * later), or Read ({@code r}) and Delete ({@code d}) together, as Move-AzDataLakeGen2Item's source SAS has them.
     */
    public Optional<Response> authorizeRenameSource(
            AzureRequest request, String container, String path, StorageSasToken token) {
        return authorize(request, container, path, token, Operation.RENAME_SOURCE);
    }

    /**
     * Whether the SAS is one the service would accept as a credential for this container and path: well formed and
     * signed by one of the account's keys (or, for a user delegation SAS, by a valid delegation key). Resource,
     * service and permission checks are left to the operation; {@code parity-overrides.strict-storage-access} runs
     * this on every Blob request so that an operation with no permission check cannot be reached with a forged SAS.
     */
    public Optional<Response> authenticate(AzureRequest request, String container, String path, StorageSasToken token) {
        if (token.isAccountSas()) {
            return authenticateAccountSas(request, token);
        }
        Optional<StorageSasToken> effective = withStoredPolicy(request, container, token);
        if (effective.isEmpty()) {
            return Optional.of(authenticationFailed());
        }
        return authenticateServiceSas(request, container, path, token, effective.get());
    }

    private Optional<Response> authorize(
            AzureRequest request,
            String container,
            String path,
            StorageSasToken token,
            Operation operation
    ) {
        if (token.isAccountSas()) {
            return authorizeAccountSas(request, container, path, token, operation::allowedBy);
        }
        Optional<StorageSasToken> effective = withStoredPolicy(request, container, token);
        if (effective.isEmpty()) {
            return Optional.of(authenticationFailed());
        }
        Optional<Response> unauthenticated = authenticateServiceSas(request, container, path, token, effective.get());
        if (unauthenticated.isPresent()) {
            return unauthenticated;
        }
        if (!resourceCoversPath(request, effective.get(), path)) {
            return Optional.of(authorizationPermissionMismatch());
        }
        if (!operation.allowedBy(effective.get())) {
            return Optional.of(authorizationPermissionMismatch());
        }
        return Optional.empty();
    }

    /**
     * A service SAS that names a stored access policy ({@code si}) takes its start, expiry and permissions from the
     * container's policy. Empty when the container holds no such policy (removing a policy revokes every SAS signed
     * against it) or when the SAS repeats a field the policy already sets, which Azure refuses too.
     */
    private Optional<StorageSasToken> withStoredPolicy(AzureRequest request, String container, StorageSasToken token) {
        if (token.identifier() == null || token.isUserDelegation()) {
            return Optional.of(token);
        }
        return token.withStoredPolicy(policies.find(request.accountName(), container, token.identifier()));
    }

    /**
     * Checks a service SAS: {@code token} is the SAS as the request carries it, which is what its signature covers;
     * {@code effective} is the same SAS with any stored access policy applied.
     */
    private Optional<Response> authenticateServiceSas(
            AzureRequest request,
            String container,
            String path,
            StorageSasToken token,
            StorageSasToken effective
    ) {
        if (token.isUserDelegation() && token.identifier() != null) {
            // Learn (Create a user delegation SAS): stored access policies aren't supported for a user delegation
            // SAS. Learn names no error code; AuthorizationFailure is what Azurite answers.
            return Optional.of(StorageAccessRefusal.authorizationFailure().toXml());
        }
        if (effective.resource() == null) {
            return Optional.of(authenticationFailed());
        }
        Optional<StorageAccessRefusal> outOfTime = StorageAccessRefusal.timeWindowRefusal(effective);
        if (outOfTime.isPresent()) {
            return outOfTime.map(StorageAccessRefusal::toXml);
        }
        if (!isSupportedResource(token.resource()) || layoutFor(token.version()) == null
                || token.delegatedUserTenantId() != null || token.delegatedUserObjectId() != null) {
            return Optional.of(authenticationFailed());
        }
        if (token.isUserDelegation() && !delegationKeyValid(token)) {
            return Optional.of(authenticationFailed());
        }
        if (!token.isUserDelegation() && "d".equals(token.resource())
                && (token.directoryDepth() == null
                    || LocalDate.parse(token.version()).isBefore(LocalDate.parse("2020-02-10")))) {
            return Optional.of(authenticationFailed());
        }
        Optional<String> mismatch = signatureMismatch(request, container, path, token);
        if (mismatch.isPresent()) {
            return Optional.of(AuthenticationFailed.xml(mismatch));
        }
        return Optional.empty();
    }

    private static boolean delegationKeyValid(StorageSasToken token) {
        if (!UserDelegationKeyMaterial.SIGNED_OBJECT_ID.equals(token.signedObjectId())
                || !UserDelegationKeyMaterial.SIGNED_TENANT_ID.equals(token.signedTenantId())
                || !"b".equals(token.signedKeyService())
                || token.signedKeyVersion() == null) {
            return false;
        }

        Optional<Instant> keyStart = token.parsedSignedKeyStart().map(OffsetDateTime::toInstant);
        Optional<Instant> keyExpiry = token.parsedSignedKeyExpiry().map(OffsetDateTime::toInstant);
        Optional<Instant> sasExpiry = token.parsedExpiryTime().map(OffsetDateTime::toInstant);
        if (keyStart.isEmpty() || keyExpiry.isEmpty() || sasExpiry.isEmpty()) {
            return false;
        }

        Instant now = Instant.now();
        return !keyStart.get().isAfter(now)
                && keyExpiry.get().isAfter(now)
                && !sasExpiry.get().isAfter(keyExpiry.get());
    }

    /**
     * An account SAS to the Blob service: signed by one of the account's keys, then granting the Blob service
     * ({@code ss}), the level the request addresses ({@code srt}: the service, a container, or an object) and the
     * operation's permission, checked in that order.
     */
    private Optional<Response> authorizeAccountSas(
            AzureRequest request,
            String container,
            String path,
            StorageSasToken token,
            Predicate<StorageSasToken> allowed
    ) {
        Optional<Response> unauthenticated = authenticateAccountSas(request, token);
        if (unauthenticated.isPresent()) {
            return unauthenticated;
        }
        return StorageAccessRefusal.accountScopeRefusal(token, 'b', resourceLevel(container, path), allowed)
                .map(StorageAccessRefusal::toXml);
    }

    /** The account SAS resource type ({@code srt}) a request addresses: the service, a container, or an object. */
    private static char resourceLevel(String container, String path) {
        if (container == null || container.isBlank()) {
            return 's';
        }
        String normalized = normalizePath(path);
        if (normalized == null || normalized.isBlank()) {
            return 'c';
        }
        return 'o';
    }

    /**
     * An account SAS for an operation with no permission check of its own: the same checks as the other operations,
     * with the operation's permission being any one of {@code alternatives} (each a set of letters it needs all of).
     */
    public Optional<Response> authorizeAccountSas(
            AzureRequest request, String container, String path, StorageSasToken token, String... alternatives) {
        return authorizeAccountSas(request, container, path, token, sas -> sas.grantsAnyOf(alternatives));
    }

    private Optional<Response> authenticateAccountSas(AzureRequest request, StorageSasToken token) {
        if (token.permissions() == null || token.expiryTime() == null) {
            return Optional.of(authenticationFailed());
        }
        if (!token.isValidAt(Instant.now())) {
            return Optional.of(authenticationFailed());
        }
        String stringToSign = token.accountStringToSign(request.accountName());
        if (keys.signer(request.accountName(), stringToSign, token.signature()).isEmpty()) {
            return Optional.of(AuthenticationFailed.xml(Optional.of(signatureMismatch(stringToSign))));
        }
        return Optional.empty();
    }

    /** The string the request's service SAS signs, when the key it names did not sign it. */
    private Optional<String> signatureMismatch(
            AzureRequest request, String container, String path, StorageSasToken token) {
        String canonicalName = canonicalName(request.accountName(), container, signedPath(token, path));
        if (!token.isUserDelegation()) {
            String signedFields = serviceStringToSign(token, canonicalName);
            return keys.signer(request.accountName(), signedFields, token.signature()).isPresent()
                    ? Optional.empty() : Optional.of(signatureMismatch(signedFields));
        }
        String signedFields = stringToSign(request, token, canonicalName);
        String expected = hmac(keyMaterial.signingKeyForAccount(request.accountName()), signedFields);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                token.signature().getBytes(StandardCharsets.UTF_8)
        ) ? Optional.empty() : Optional.of(signatureMismatch(signedFields));
    }

    // Service SAS has its own layout; delegation-key and agent fields are not included.
    private static String serviceStringToSign(StorageSasToken token, String canonicalName) {
        List<String> fields = new ArrayList<>(Arrays.asList(
                value(token.permissions()), value(token.startTime()), value(token.expiryTime()),
                canonicalName, value(token.identifier()), value(token.ipRange()), value(token.protocol()),
                value(token.version()), value(token.resource()), value(token.snapshotTime())));
        if (!LocalDate.parse(token.version()).isBefore(LocalDate.parse("2020-12-06"))) {
            fields.add(value(token.encryptionScope()));
        }
        fields.addAll(Arrays.asList(value(token.cacheControl()), value(token.contentDisposition()),
                value(token.contentEncoding()), value(token.contentLanguage()), value(token.contentType())));
        return String.join("\n", fields);
    }

    private static String signedPath(StorageSasToken token, String requestPath) {
        if ("c".equals(token.resource())) {
            return null;
        }
        if ("d".equals(token.resource())) {
            return signedDirectoryPath(token, requestPath);
        }
        return requestPath;
    }

    private static String canonicalName(String account, String container, String path) {
        if (path == null || path.isBlank()) {
            return "/blob/" + account + "/" + container;
        }
        return "/blob/" + account + "/" + container + "/" + normalizePath(path);
    }

    private static String stringToSign(AzureRequest request, StorageSasToken token, String canonicalName) {
        SasLayout layout = layoutFor(token.version());
        if (layout == null) {
            throw new IllegalArgumentException("Unsupported SAS version");
        }
        List<String> fields = new ArrayList<>(Arrays.asList(
                value(token.permissions()),
                value(token.startTime()),
                value(token.expiryTime()),
                canonicalName,
                value(token.signedObjectId()),
                value(token.signedTenantId()),
                value(token.signedKeyStart()),
                value(token.signedKeyExpiry()),
                value(token.signedKeyService()),
                value(token.signedKeyVersion())
        ));
        if (layout.includesAgentFields()) {
            fields.add(value(token.preauthorizedAgentObjectId()));
            fields.add(value(token.agentObjectId()));
            fields.add(value(token.correlationId()));
        }
        if (layout.includesDelegatedUser()) {
            fields.add(value(token.delegatedUserTenantId()));
            fields.add(value(token.delegatedUserObjectId()));
        }
        fields.addAll(Arrays.asList(
                value(token.ipRange()),
                value(token.protocol()),
                value(token.version()),
                value(token.resource())
        ));
        if (layout.includesSnapshot()) {
            fields.add(value(token.snapshotTime()));
        }
        if (layout.includesEncryptionScope()) {
            fields.add(value(token.encryptionScope()));
        }
        if (layout.includesRequestConstraints()) {
            fields.add(canonicalizedHeaders(request, token.signedRequestHeaders()));
            fields.add(canonicalizedQueryParameters(request, token.signedRequestQueryParameters()));
        }
        fields.addAll(Arrays.asList(
                value(token.cacheControl()),
                value(token.contentDisposition()),
                value(token.contentEncoding()),
                value(token.contentLanguage()),
                value(token.contentType())
        ));
        return String.join("\n", fields);
    }

    private static String canonicalizedHeaders(AzureRequest request, String names) {
        if (names == null) {
            return "";
        }
        StringBuilder result = new StringBuilder();
        for (String name : names.split(",", -1)) {
            String header = name.trim().toLowerCase(Locale.ROOT);
            if (header.isEmpty()) {
                return "__invalid__";
            }
            String value = request.headers().getHeaderString(header);
            if (value == null) {
                return "__missing__";
            }
            result.append(header).append(':').append(value).append('\n');
        }
        return result.toString();
    }

    private static String canonicalizedQueryParameters(AzureRequest request, String names) {
        if (names == null) {
            return "";
        }
        StringBuilder result = new StringBuilder();
        for (String name : names.split(",", -1)) {
            String parameter = name.trim();
            List<String> values = request.queryParamsMulti().get(parameter);
            if (parameter.isEmpty() || values == null || values.isEmpty()) {
                return "__missing__";
            }
            result.append('\n').append(parameter).append('=').append(String.join(",", values));
        }
        return result.toString();
    }

    private static SasLayout layoutFor(String version) {
        try {
            LocalDate parsed = LocalDate.parse(version);
            if (parsed.isBefore(LocalDate.parse("2018-11-09"))) {
                return null;
            }
            if (!parsed.isBefore(LocalDate.parse("2026-04-06"))) {
                return SasLayout.REQUEST_CONSTRAINTS;
            }
            if (!parsed.isBefore(LocalDate.parse("2025-07-05"))) {
                return SasLayout.DELEGATED_USER;
            }
            if (!parsed.isBefore(LocalDate.parse("2020-12-06"))) {
                return SasLayout.ENCRYPTION_SCOPE;
            }
            if (!parsed.isBefore(LocalDate.parse("2020-02-10"))) {
                return SasLayout.SNAPSHOT;
            }
            return SasLayout.LEGACY;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String hmac(String base64Key, String stringToSign) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(base64Key), HMAC_SHA256));
            return Base64.getEncoder().encodeToString(mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to compute SAS signature", e);
        }
    }

    private static boolean resourceCoversPath(AzureRequest request, StorageSasToken token, String path) {
        String normalizedPath = normalizePath(path);
        return switch (token.resource()) {
            case "c" -> true;
            case "b" -> normalizedPath != null && !normalizedPath.isBlank();
            case "d" -> signedDirectoryPath(token, normalizedPath) != null;
            case "bs" -> normalizedPath != null && !normalizedPath.isBlank()
                    && token.snapshotTime() != null
                    && token.snapshotTime().equals(request.queryParams().get("snapshot"));
            case "bv" -> normalizedPath != null && !normalizedPath.isBlank()
                    && token.snapshotTime() != null
                    && token.snapshotTime().equals(request.queryParams().get("versionid"))
                    && !request.queryParams().containsKey("snapshot");
            default -> false;
        };
    }

    private static String signedDirectoryPath(StorageSasToken token, String path) {
        String normalizedPath = normalizePath(path);
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return null;
        }
        if (token.directoryDepth() == null) {
            return normalizedPath;
        }
        try {
            int depth = Integer.parseInt(token.directoryDepth());
            if (depth <= 0) {
                return null;
            }
            String[] segments = normalizedPath.split("/");
            if (segments.length < depth) {
                return null;
            }
            return String.join("/", Arrays.copyOf(segments, depth));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isSupportedResource(String resource) {
        return "c".equals(resource) || "b".equals(resource) || "d".equals(resource) || "bs".equals(resource)
                || "bv".equals(resource);
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return null;
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        return path;
    }

    private static String value(String value) {
        return value == null ? "" : value;
    }

    private static Response authenticationFailed() {
        return AuthenticationFailed.xml(Optional.empty());
    }

    private static Response authorizationPermissionMismatch() {
        return new AzureErrorResponse("AuthorizationPermissionMismatch",
                "This request is not authorized to perform this operation using this permission.")
                .toXmlResponse(Response.Status.FORBIDDEN.getStatusCode());
    }

    private enum Operation {
        READ {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('r');
            }
        },
        LIST {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('l');
            }
        },
        CREATE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasAnyPermission('c', 'w');
            }
        },
        WRITE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('w');
            }
        },
        DELETE_VERSION {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('x');
            }
        },
        PERMANENT_DELETE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('y');
            }
        },
        DELETE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('d');
            }
        },
        APPEND {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasAnyPermission('a', 'w');
            }
        },
        TAGS {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('t');
            }
        },
        FILTER {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('f');
            }
        },
        LEASE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasPermission('w');
            }
        },
        /** A break where Delete breaks a lease ({@link StorageSasAuthorization#deleteBreaksLease}); else LEASE. */
        LEASE_BREAK {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return token.hasAnyPermission('w', 'd');
            }
        },
        RENAME_DESTINATION {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return grantsMove(token) || token.hasPermission('w');
            }
        },
        RENAME_SOURCE {
            @Override
            boolean allowedBy(StorageSasToken token) {
                return grantsMove(token) || (token.hasPermission('r') && token.hasPermission('d'));
            }
        };

        abstract boolean allowedBy(StorageSasToken token);

        /** Move ({@code m}) exists from SAS version 2020-02-10; an older SAS does not grant it. */
        private static boolean grantsMove(StorageSasToken token) {
            return token.hasPermission('m') && token.version().compareTo("2020-02-10") >= 0;
        }
    }

    private enum SasLayout {
        LEGACY(false, false, true, false),
        SNAPSHOT(true, false, true, false),
        ENCRYPTION_SCOPE(true, false, true, true),
        DELEGATED_USER(true, true, true, true),
        REQUEST_CONSTRAINTS(true, true, true, true);

        private final boolean agentFields;
        private final boolean delegatedUser;
        private final boolean snapshot;
        private final boolean encryptionScope;

        SasLayout(boolean agentFields, boolean delegatedUser, boolean snapshot, boolean encryptionScope) {
            this.agentFields = agentFields;
            this.delegatedUser = delegatedUser;
            this.snapshot = snapshot;
            this.encryptionScope = encryptionScope;
        }

        boolean includesAgentFields() { return agentFields; }
        boolean includesDelegatedUser() { return delegatedUser; }
        boolean includesSnapshot() { return snapshot; }
        boolean includesEncryptionScope() { return encryptionScope; }
        boolean includesRequestConstraints() { return this == REQUEST_CONSTRAINTS; }
    }
}
