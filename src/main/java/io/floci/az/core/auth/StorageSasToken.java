package io.floci.az.core.auth;

import io.floci.az.core.SignedIdentifiers;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public record StorageSasToken(
        String version,
        String signature,
        String permissions,
        String resource,
        String startTime,
        String expiryTime,
        String signedObjectId,
        String signedTenantId,
        String signedKeyStart,
        String signedKeyExpiry,
        String signedKeyService,
        String signedKeyVersion,
        String protocol,
        String ipRange,
        String identifier,
        String preauthorizedAgentObjectId,
        String agentObjectId,
        String correlationId,
        String directoryDepth,
        String cacheControl,
        String contentDisposition,
        String contentEncoding,
        String contentLanguage,
        String contentType,
        String encryptionScope,
        String snapshotTime,
        String delegatedUserTenantId,
        String delegatedUserObjectId,
        String signedRequestHeaders,
        String signedRequestQueryParameters,
        String services,
        String resourceTypes
) {

    /** The SDKs sign the version ID of a blob version SAS ({@code bv}) in the place of the snapshot time. */
    public static Optional<StorageSasToken> from(Map<String, String> query) {
        String signature = blankToNull(query.get("sig"));
        String version = blankToNull(query.get("sv"));
        if (signature == null || version == null) {
            return Optional.empty();
        }
        String resource = blankToNull(query.get("sr"));
        String snapshotTime = blankToNull(query.get("bv".equals(resource) ? "versionid" : "snapshot"));
        return Optional.of(new StorageSasToken(
                version,
                signature,
                blankToNull(query.get("sp")),
                resource,
                blankToNull(query.get("st")),
                blankToNull(query.get("se")),
                blankToNull(query.get("skoid")),
                blankToNull(query.get("sktid")),
                blankToNull(query.get("skt")),
                blankToNull(query.get("ske")),
                blankToNull(query.get("sks")),
                blankToNull(query.get("skv")),
                blankToNull(query.get("spr")),
                blankToNull(query.get("sip")),
                blankToNull(query.get("si")),
                blankToNull(query.get("saoid")),
                blankToNull(query.get("suoid")),
                blankToNull(query.get("scid")),
                blankToNull(query.get("sdd")),
                blankToNull(query.get("rscc")),
                blankToNull(query.get("rscd")),
                blankToNull(query.get("rsce")),
                blankToNull(query.get("rscl")),
                blankToNull(query.get("rsct")),
                blankToNull(query.get("ses")),
                snapshotTime,
                blankToNull(query.get("skdutid")),
                blankToNull(query.get("sduoid")),
                blankToNull(query.get("srh")),
                blankToNull(query.get("srq")),
                blankToNull(query.get("ss")),
                blankToNull(query.get("srt"))
        ));
    }

    /**
     * This SAS with the start, expiry and permissions a stored access policy supplied. Only the checks use it: the
     * signature covers the fields as the SAS itself carries them.
     */
    public StorageSasToken withAccessPolicy(String start, String expiry, String granted) {
        return new StorageSasToken(version, signature, granted, resource, start, expiry, signedObjectId,
                signedTenantId, signedKeyStart, signedKeyExpiry, signedKeyService, signedKeyVersion, protocol, ipRange,
                identifier, preauthorizedAgentObjectId, agentObjectId, correlationId, directoryDepth, cacheControl,
                contentDisposition, contentEncoding, contentLanguage, contentType, encryptionScope, snapshotTime,
                delegatedUserTenantId, delegatedUserObjectId, signedRequestHeaders, signedRequestQueryParameters,
                services, resourceTypes);
    }

    /**
     * This SAS with the policy its {@code si} names, looked up in {@code policies} (a queue's or table's stored
     * access policies), applied as {@link #withStoredPolicy} does; this SAS unchanged when it names none.
     */
    public Optional<StorageSasToken> withStoredPolicyFrom(List<SignedIdentifiers.SignedIdentifier> policies) {
        if (identifier == null) {
            return Optional.of(this);
        }
        return withStoredPolicy(policies.stream().filter(policy -> identifier.equals(policy.id())).findFirst());
    }

    /**
     * This SAS with the stored access policy its {@code si} names applied: the policy supplies the start, expiry and
     * permissions the SAS leaves out. Empty when the resource holds no such policy (removing a policy revokes every
     * SAS signed against it) or when the SAS repeats a field the policy already sets, which Azure refuses too.
     */
    public Optional<StorageSasToken> withStoredPolicy(Optional<SignedIdentifiers.SignedIdentifier> stored) {
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        SignedIdentifiers.AccessPolicy policy = stored.get().accessPolicy();
        if (policy == null) {
            return Optional.of(this);
        }
        if (bothSet(policy.start(), startTime) || bothSet(policy.expiry(), expiryTime)
                || bothSet(policy.permission(), permissions)) {
            return Optional.empty();
        }
        return Optional.of(withAccessPolicy(firstSet(startTime, policy.start()), firstSet(expiryTime, policy.expiry()),
                firstSet(permissions, policy.permission())));
    }

    private static boolean bothSet(String fromPolicy, String fromToken) {
        return fromPolicy != null && !fromPolicy.isBlank() && fromToken != null;
    }

    private static String firstSet(String fromToken, String fromPolicy) {
        if (fromToken != null) {
            return fromToken;
        }
        if (fromPolicy == null || fromPolicy.isBlank()) {
            return null;
        }
        return fromPolicy.trim();
    }

    public Optional<OffsetDateTime> parsedStartTime() {
        return parseDate(startTime);
    }

    public Optional<OffsetDateTime> parsedExpiryTime() {
        return parseDate(expiryTime);
    }

    /**
     * Whether {@code now} is within the SAS's start ({@code st}) and expiry ({@code se}) times. Either may be
     * absent; one that does not parse fails.
     */
    public boolean isValidAt(Instant now) {
        boolean started = startTime == null || parsedStartTime()
                .filter(start -> !start.toInstant().isAfter(now)).isPresent();
        boolean unexpired = expiryTime == null || parsedExpiryTime()
                .filter(expiry -> expiry.toInstant().isAfter(now)).isPresent();
        return started && unexpired;
    }

    /**
     * Whether {@code spr} is absent or one of the two values Learn permits, {@code https} and {@code https,http}. Azure
     * refuses any other value, {@code http} included, as {@code 403 AuthenticationFailed} (live probe 2026-12-13).
     */
    public boolean hasPermittedProtocol() {
        if (protocol == null) {
            return true;
        }
        String signed = protocol.trim().toLowerCase(Locale.ROOT);
        return "https".equals(signed) || "https,http".equals(signed);
    }

    /**
     * Whether the SAS's signed protocol ({@code spr}) lets a request over {@code scheme} through: {@code https}
     * admits HTTPS only, and {@code https,http} or no value admits both. Those are the only values Learn's SAS pages
     * permit ("HTTP only isn't a permitted value"), so any other, {@code http} included, admits neither.
     */
    public boolean allowsScheme(String scheme) {
        if (protocol == null) {
            return true;
        }
        String signed = protocol.trim().toLowerCase(Locale.ROOT);
        if ("https,http".equals(signed)) {
            return true;
        }
        if (!"https".equals(signed)) {
            return false;
        }
        return "https".equalsIgnoreCase(scheme);
    }

    public Optional<OffsetDateTime> parsedSignedKeyStart() {
        return parseDate(signedKeyStart);
    }

    public Optional<OffsetDateTime> parsedSignedKeyExpiry() {
        return parseDate(signedKeyExpiry);
    }

    public boolean hasPermission(char permission) {
        return permissions != null && permissions.indexOf(permission) >= 0;
    }

    public boolean isUserDelegation() {
        return signedObjectId != null || signedTenantId != null || signedKeyStart != null
                || signedKeyExpiry != null || signedKeyService != null || signedKeyVersion != null;
    }

    /** An account SAS: it names the services ({@code ss}) and resource types ({@code srt}) it grants. */
    public boolean isAccountSas() {
        return services != null && resourceTypes != null;
    }

    /**
     * The string an account SAS signs (Create an account SAS): version 2020-12-06 added the signed encryption scope,
     * and every field ends with a newline.
     */
    public String accountStringToSign(String account) {
        StringBuilder fields = new StringBuilder();
        for (String field : new String[] {account, permissions, services, resourceTypes, startTime, expiryTime,
                ipRange, protocol, version}) {
            fields.append(field == null ? "" : field).append('\n');
        }
        if (version.compareTo("2020-12-06") >= 0) {
            fields.append(encryptionScope == null ? "" : encryptionScope).append('\n');
        }
        return fields.toString();
    }

    /** Whether the SAS grants every permission in {@code required}; an empty string needs none. */
    public boolean grantsAll(String required) {
        for (char permission : required.toCharArray()) {
            if (!hasPermission(permission)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the SAS grants every permission of at least one of {@code alternatives}, as Azure's account SAS table
     * reads ("Create or Write", "Add and Update"). No alternatives needs no permission.
     */
    public boolean grantsAnyOf(String... alternatives) {
        if (alternatives.length == 0) {
            return true;
        }
        for (String alternative : alternatives) {
            if (grantsAll(alternative)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasAnyPermission(char... candidates) {
        for (char candidate : candidates) {
            if (hasPermission(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A SAS time in one of the ISO 8601 UTC formats Azure Storage accepts, a date alone ({@code YYYY-MM-DD}) among
     * them, read as midnight UTC as the Azure Storage SDKs read it.
     */
    private static Optional<OffsetDateTime> parseDate(String value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(OffsetDateTime.parse(value));
        } catch (DateTimeParseException e) {
            try {
                return Optional.of(LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toOffsetDateTime());
            } catch (DateTimeParseException notADate) {
                return Optional.empty();
            }
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
