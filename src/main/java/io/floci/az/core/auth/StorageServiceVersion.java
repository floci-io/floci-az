package io.floci.az.core.auth;

import io.floci.az.core.AzureRequest;

/**
 * The service version a Storage request asks for in {@code x-ms-version}. Versions are {@code YYYY-MM-DD} strings, so
 * they compare as text.
 */
public final class StorageServiceVersion {

    /** What a request without {@code x-ms-version} is read as: the current version, later than every dated one. */
    public static final String LATEST = "9999-12-31";

    private StorageServiceVersion() {
    }

    /** The request's {@code x-ms-version}; a request without one is read as the current version ({@link #LATEST}). */
    public static String of(AzureRequest request) {
        String version = header(request);
        if (version == null) {
            return LATEST;
        }
        return version;
    }

    /** Whether the request's service version, read as {@link #of} reads it, is {@code version} or later. */
    public static boolean atLeast(AzureRequest request, String version) {
        return of(request).compareTo(version) >= 0;
    }

    /**
     * The version a SAS request's version-dependent permission rules follow: the request's {@code x-ms-version} when
     * it sends one, otherwise the SAS's signed version ({@code sv}). A live probe against Azure on 2026-12-13 showed
     * this for Delete breaking a lease with an account SAS: an {@code sv=2017-04-17} SAS broke the lease at
     * {@code x-ms-version 2025-11-05}, an {@code sv=2022-11-02} SAS was refused at {@code x-ms-version 2017-04-17}, and
     * without {@code x-ms-version} the SAS's {@code sv} decided.
     */
    public static String forSas(AzureRequest request, StorageSasToken token) {
        String version = header(request);
        if (version == null) {
            return token.version();
        }
        return version;
    }

    private static String header(AzureRequest request) {
        if (request.headers() == null) {
            return null;
        }
        return request.headers().getHeaderString("x-ms-version");
    }
}
