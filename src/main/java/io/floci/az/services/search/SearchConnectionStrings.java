package io.floci.az.services.search;

import io.floci.az.core.arm.ArmResourceId;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Reads which floci-az account a data source's connection string names. The credential is not read here: only
 * {@code parity-overrides.strict-storage-keys} checks it, in {@link SearchIndexerSources}.
 *
 * <ul>
 *   <li>Storage ({@code azureblob}, {@code adlsgen2}, {@code azuretable}): {@code AccountName=}; else the account of
 *       a {@code BlobEndpoint}, {@code DfsEndpoint} or {@code TableEndpoint}; else {@code devstoreaccount1} for
 *       {@code UseDevelopmentStorage=true}; else the name of a {@code ResourceId=} that names a storage account.</li>
 *   <li>Cosmos DB ({@code cosmosdb}): the account of {@code AccountEndpoint}, or of a {@code ResourceId=}, and the
 *       database of {@code Database=}.</li>
 * </ul>
 *
 * <p>An endpoint names its account by its host's first label, {@code myaccount.blob.core.windows.net}, or, when the
 * host is an address or a single name such as {@code localhost}, by its first path segment, as floci-az's path-style
 * URLs do: {@code http://localhost:4577/myaccount} or {@code http://localhost:4577/myaccount-cosmos}.
 */
final class SearchConnectionStrings {

    static final String DEVELOPMENT_ACCOUNT = "devstoreaccount1";
    private static final List<String> STORAGE_ENDPOINTS = List.of("blobendpoint", "dfsendpoint", "tableendpoint");
    private static final List<String> PATH_SUFFIXES = List.of("-cosmos", "-table");
    private static final Pattern IP_V4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** The account and database a Cosmos DB connection string names. */
    record Cosmos(String account, String database) {
    }

    private SearchConnectionStrings() {
    }

    /** The storage account a connection string names, or empty when it names none. */
    static Optional<String> storageAccount(String connectionString) {
        Map<String, String> parts = parts(connectionString);
        if (parts.get("accountname") instanceof String name && !name.isBlank()) {
            return Optional.of(name);
        }
        for (String endpoint : STORAGE_ENDPOINTS) {
            Optional<String> account = endpointAccount(parts.get(endpoint));
            if (account.isPresent()) {
                return account;
            }
        }
        if ("true".equalsIgnoreCase(parts.get("usedevelopmentstorage"))) {
            return Optional.of(DEVELOPMENT_ACCOUNT);
        }
        return resourceName(parts.get("resourceid"), "storageAccounts");
    }

    /** The Cosmos DB account and database a connection string names, or empty when it names no account. */
    static Optional<Cosmos> cosmos(String connectionString) {
        Map<String, String> parts = parts(connectionString);
        Optional<String> account = endpointAccount(parts.get("accountendpoint"));
        if (account.isEmpty()) {
            account = resourceName(parts.get("resourceid"), "databaseAccounts");
        }
        return account.map(name -> new Cosmos(name, parts.get("database")));
    }

    /** The {@code Key=Value} parts of a connection string, the keys lower-cased; a value may hold {@code =}. */
    static Map<String, String> parts(String connectionString) {
        Map<String, String> parts = new LinkedHashMap<>();
        if (connectionString == null) {
            return parts;
        }
        for (String part : connectionString.split(";")) {
            int equals = part.indexOf('=');
            if (equals > 0) {
                parts.put(part.substring(0, equals).trim().toLowerCase(Locale.ROOT),
                        part.substring(equals + 1).trim());
            }
        }
        return parts;
    }

    /**
     * The account an endpoint URL names: its first path segment when it has a path, as floci-az's path-style URLs
     * do on any host ({@code http://host.docker.internal:4577/acct}), else its host's first label, as Azure's
     * endpoints do ({@code https://acct.blob.core.windows.net}).
     */
    static Optional<String> endpointAccount(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(endpoint.trim());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String host = uri.getHost();
        if (host == null) {
            return Optional.empty();
        }
        String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("^/+", "");
        String first = path.contains("/") ? path.substring(0, path.indexOf('/')) : path;
        if (first.isEmpty()) {
            return host.contains(".") && !address(host) ? Optional.of(host.substring(0, host.indexOf('.')))
                    : Optional.empty();
        }
        for (String suffix : PATH_SUFFIXES) {
            if (first.endsWith(suffix)) {
                return Optional.of(first.substring(0, first.length() - suffix.length()));
            }
        }
        return Optional.of(first);
    }

    /** Whether a host is an IPv4 or IPv6 address rather than a name. */
    private static boolean address(String host) {
        return IP_V4.matcher(host).matches() || host.startsWith("[") || host.contains(":");
    }

    /** The name of an ARM resource id whose last type is {@code type}. */
    private static Optional<String> resourceName(String resourceId, String type) {
        return ArmResourceId.parse(resourceId)
                .filter(id -> id.typePath() != null && id.typePath().toLowerCase(Locale.ROOT)
                        .endsWith("/" + type.toLowerCase(Locale.ROOT)))
                .map(ArmResourceId::name);
    }
}
