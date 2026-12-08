package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.blob.BlobServiceHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Where a site that runs from a package URL ({@code WEBSITE_RUN_FROM_PACKAGE=https://...}) gets its zip. A URL that
 * names a blob floci-az serves is read in-process from the Blob service, so it needs no DNS entry for the account's
 * host and its SAS is not checked, as floci-az checks none: the account's own host
 * ({@code {account}.blob.core.windows.net} and the other clouds' suffixes), the emulator form
 * ({@code {account}.blob.localhost}), or a path-style URL on floci-az's own address
 * ({@code http://localhost:4577/{account}/{container}/{blob}}). Any other URL is fetched over HTTP, following
 * redirects, as App Service fetches it.
 */
@ApplicationScoped
public class WebSitePackageSource {

    /** The App Service and Blob limit on how long a package fetch may take before the site fails to start. */
    private static final Duration FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    /** The Blob host suffix of every cloud the catalog settles one for. */
    private static final List<String> BLOB_SUFFIXES = CloudCatalog.all().stream()
        .flatMap(cloud -> cloud.suffix(CloudSuffix.BLOB).stream())
        .distinct()
        .toList();

    private final BlobServiceHandler blobs;
    private final EmulatorConfig config;
    private final HttpClient http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Inject
    public WebSitePackageSource(BlobServiceHandler blobs, EmulatorConfig config) {
        this.blobs = blobs;
        this.config = config;
    }

    /**
     * The zip at {@code url}, which the caller closes.
     *
     * @throws IOException when the URL names a blob that does not exist, answers other than 200, or cannot be reached
     */
    public InputStream open(String url) throws IOException {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("WEBSITE_RUN_FROM_PACKAGE is not a URL");
        }
        Optional<BlobLocation> blob = flociBlob(uri);
        if (blob.isPresent()) {
            return readBlob(blob.get(), uri);
        }
        return fetch(uri);
    }

    /** The blob floci-az serves that {@code uri} names; empty when it names none, so it is fetched over HTTP. */
    Optional<BlobLocation> flociBlob(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        List<String> segments = segments(uri);
        for (String suffix : BLOB_SUFFIXES) {
            if (host.endsWith("." + suffix)) {
                return location(host.substring(0, host.length() - suffix.length() - 1), segments);
            }
        }
        String[] labels = host.split("\\.");
        if (labels.length >= 3 && "blob".equals(labels[1])) {
            return location(labels[0], segments);
        }
        if (isEmulatorAddress(uri) && !segments.isEmpty()) {
            return location(segments.getFirst(), segments.subList(1, segments.size()));
        }
        return Optional.empty();
    }

    private static Optional<BlobLocation> location(String account, List<String> segments) {
        if (account.isEmpty() || account.contains(".") || segments.size() < 2) {
            return Optional.empty();
        }
        return Optional.of(new BlobLocation(account, segments.getFirst(),
            String.join("/", segments.subList(1, segments.size()))));
    }

    /** The path's segments, percent-decoded, without empty ones. */
    private static List<String> segments(URI uri) {
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return Arrays.stream(path.split("/"))
            .filter(segment -> !segment.isEmpty())
            .map(segment -> URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8))
            .toList();
    }

    /** Whether {@code uri} is floci-az's own address: its base URL's, or a loopback host on its port. */
    private boolean isEmulatorAddress(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        for (String base : List.of(config.baseUrl(), config.effectiveBaseUrl())) {
            URI baseUri = URI.create(base);
            if (host.equalsIgnoreCase(baseUri.getHost()) && port == baseUri.getPort()) {
                return true;
            }
        }
        return LOOPBACK_HOSTS.contains(host) && port == config.port();
    }

    private InputStream readBlob(BlobLocation location, URI uri) throws IOException {
        boolean listed = blobs.listBlobs(location.account(), location.container(), location.blob()).stream()
            .anyMatch(candidate -> !candidate.directory() && location.blob().equals(candidate.name()));
        Optional<byte[]> data = listed
            ? blobs.readBlob(location.account(), location.container(), location.blob())
            : Optional.empty();
        if (data.isEmpty()) {
            throw new IOException("the blob " + withoutQuery(uri) + " does not exist");
        }
        return new ByteArrayInputStream(data.get());
    }

    private InputStream fetch(URI uri) throws IOException {
        try {
            HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(uri).timeout(FETCH_TIMEOUT).GET()
                .build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                response.body().close();
                throw new IOException(withoutQuery(uri) + " answered " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while fetching " + withoutQuery(uri), e);
        } catch (IllegalArgumentException e) {
            throw new IOException("WEBSITE_RUN_FROM_PACKAGE is not an HTTP URL");
        }
    }

    /** The URL without its query, which holds a SAS token when there is one, for messages that pages and logs show. */
    static String withoutQuery(URI uri) {
        return uri.getScheme() + "://" + uri.getRawAuthority() + (uri.getRawPath() == null ? "" : uri.getRawPath());
    }

    /** A blob floci-az serves: its account, container and name. */
    record BlobLocation(String account, String container, String blob) {
    }
}
