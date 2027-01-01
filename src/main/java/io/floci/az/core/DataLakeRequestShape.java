package io.floci.az.core;

import jakarta.ws.rs.core.HttpHeaders;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Tells a Data Lake Storage Gen2 (DFS) operation from a Blob or Queue one by its method, query and headers.
 *
 * <p>Azure tells them apart by the host, {@code {account}.dfs...} or {@code {account}.blob...}. The path-style
 * address {@code /{account}/{filesystem}} has one host for every service, so only the operations whose shape the Blob
 * API does not have can be recognised there. A plain read, properties or delete request looks the same in both APIs
 * and is not one of them, and neither is one that carries a parameter or header only the Blob API has.
 *
 * @see <a href="https://learn.microsoft.com/en-us/rest/api/storageservices/data-lake-storage-gen2">Data Lake Storage
 *      Gen2 REST API</a>
 */
public final class DataLakeRequestShape {

    private static final String FILESYSTEM = "filesystem";
    private static final List<String> BLOB_PARAMETERS = List.of("comp", "restype", "snapshot", "versionid");
    private static final List<String> BLOB_HEADERS = List.of("x-ms-blob-type", "x-ms-delete-snapshots");
    private static final Set<String> CREATED_RESOURCES = Set.of(FILESYSTEM, "file", "directory");
    private static final Set<String> READ_ACTIONS = Set.of("getStatus", "getAccessControl", "checkAccess");
    private static final Set<String> UPDATE_ACTIONS = Set.of(
            "append", "flush", "setProperties", "setAccessControl", "setAccessControlRecursive");

    private DataLakeRequestShape() {
    }

    /** @param query the value of a query parameter by its name, null when the request does not have it */
    public static boolean matches(String method, UnaryOperator<String> query, HttpHeaders headers) {
        if (BLOB_PARAMETERS.stream().anyMatch(name -> query.apply(name) != null)
                || BLOB_HEADERS.stream().anyMatch(name -> headers.getHeaderString(name) != null)) {
            return false;
        }
        String resource = Objects.requireNonNullElse(query.apply("resource"), "");
        String action = Objects.requireNonNullElse(query.apply("action"), "");
        return switch (method.toUpperCase(Locale.ROOT)) {
            case "GET" -> FILESYSTEM.equals(resource);
            case "HEAD" -> FILESYSTEM.equals(resource) || READ_ACTIONS.contains(action);
            case "PUT", "PATCH" -> CREATED_RESOURCES.contains(resource) || UPDATE_ACTIONS.contains(action)
                    || headers.getHeaderString("x-ms-rename-source") != null;
            case "DELETE" -> FILESYSTEM.equals(resource) || query.apply("recursive") != null;
            case "POST" -> headers.getHeaderString("x-ms-lease-action") != null;
            default -> false;
        };
    }
}
