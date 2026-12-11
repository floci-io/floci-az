package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.auth.AuthPipeline;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.blob.BlobServiceHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Where a site that runs from a package URL ({@code WEBSITE_RUN_FROM_PACKAGE=https://...}) gets its zip. A URL that
 * names a blob floci-az serves is read in-process, as a Get Blob of that URL: the account's own host
 * ({@code {account}.blob.core.windows.net} and the other clouds' suffixes), the emulator form on floci-az's own
 * hostnames ({@code {account}.blob.localhost}), or a path-style URL on floci-az's own address
 * ({@code http://localhost:4577/{account}/{container}/{blob}}). It needs no DNS entry for the account's host, and the
 * Blob service answers it as it answers that GET: a SAS in the query is checked, {@code snapshot} selects a snapshot,
 * and a blob written with a customer-provided key is refused. Any other URL is fetched over HTTP, following redirects,
 * as App Service fetches it, within one deadline for the whole download.
 */
@ApplicationScoped
public class WebSitePackageSource {

    /** The App Service and Blob limit on how long a package fetch may take before the site fails to start. */
    private static final Duration FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final String BLOB_LABEL = ".blob.";

    /** The Blob host suffix of every cloud the catalog settles one for. */
    private static final List<String> BLOB_SUFFIXES = CloudCatalog.all().stream()
        .flatMap(cloud -> cloud.suffix(CloudSuffix.BLOB).stream())
        .distinct()
        .toList();

    private final BlobServiceHandler blobs;
    private final AuthPipeline auth;
    private final EmulatorConfig config;
    private final Duration fetchTimeout;
    private final HttpClient http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Inject
    public WebSitePackageSource(BlobServiceHandler blobs, AuthPipeline auth, EmulatorConfig config) {
        this(blobs, auth, config, FETCH_TIMEOUT);
    }

    WebSitePackageSource(BlobServiceHandler blobs, AuthPipeline auth, EmulatorConfig config, Duration fetchTimeout) {
        this.blobs = blobs;
        this.auth = auth;
        this.config = config;
        this.fetchTimeout = fetchTimeout;
    }

    /**
     * The zip at {@code url}, which the caller closes.
     *
     * @throws IOException when the URL names a blob that cannot be read, answers other than 200, or cannot be
     *                     fetched within the deadline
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
        String path = decodedPath(uri);
        for (String suffix : BLOB_SUFFIXES) {
            if (host.endsWith("." + suffix)) {
                return location(host.substring(0, host.length() - suffix.length() - 1), path);
            }
        }
        for (String emulatorHost : emulatorHosts()) {
            if (host.endsWith(BLOB_LABEL + emulatorHost)) {
                return location(host.substring(0, host.length() - BLOB_LABEL.length() - emulatorHost.length()),
                    path);
            }
        }
        if (isEmulatorAddress(uri)) {
            int slash = path.indexOf('/');
            return slash <= 0 ? Optional.empty() : location(path.substring(0, slash), path.substring(slash + 1));
        }
        return Optional.empty();
    }

    /**
     * The hostnames {@code {account}.blob.{host}} reaches floci-az on: {@code localhost}, as the Azure SDKs' emulator
     * form, and the hosts of floci-az's base URL and configured hostname.
     */
    private List<String> emulatorHosts() {
        List<String> hosts = new ArrayList<>(List.of("localhost"));
        for (String base : List.of(config.baseUrl(), config.effectiveBaseUrl())) {
            String host = URI.create(base).getHost();
            if (host != null && !hosts.contains(host.toLowerCase(Locale.ROOT))) {
                hosts.add(host.toLowerCase(Locale.ROOT));
            }
        }
        return hosts;
    }

    /** A blob of {@code account} at {@code path} ({@code {container}/{blob}}); empty when it names no blob. */
    private static Optional<BlobLocation> location(String account, String path) {
        int slash = path.indexOf('/');
        if (account.isEmpty() || account.contains(".") || slash <= 0 || slash == path.length() - 1) {
            return Optional.empty();
        }
        return Optional.of(new BlobLocation(account, path));
    }

    /**
     * The path as a Get Blob of the URL reaches the Blob service: without its leading slash, empty segments collapsed
     * as floci-az's transport collapses them ({@code a//b} is {@code a/b}), and percent-decoded. Dot segments are
     * kept, for Get Blob to resolve as it resolves them on that URL.
     */
    private static String decodedPath(URI uri) {
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return Arrays.stream(path.split("/"))
            .filter(segment -> !segment.isEmpty())
            .map(segment -> URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8))
            .collect(Collectors.joining("/"));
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

    /**
     * Reads the blob as a Get Blob of {@code uri} with no headers: the request passes the auth pipeline, so a SAS
     * outside its times is refused, and the Blob service checks its signature and permissions, selects
     * {@code snapshot}, and refuses a blob that needs a customer-provided key.
     */
    private InputStream readBlob(BlobLocation location, URI uri) throws IOException {
        Map<String, String> query = new LinkedHashMap<>();
        Map<String, List<String>> queryMulti = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = decode(eq < 0 ? pair : pair.substring(0, eq));
                String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
                query.putIfAbsent(name, value);
                queryMulti.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            }
        }
        String authority = uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
        AzureRequest request = new AzureRequest("GET", location.account(), "blob", location.path(),
            new SyntheticHttpHeaders(Map.of()), InputStream.nullInputStream(), query, queryMulti, null,
            "https".equalsIgnoreCase(uri.getScheme()), uri.getHost(), null, location.path(), uri.getRawQuery(),
            authority);
        Response response = blobs.handle(request.withAuthContext(auth.resolve(request)));
        if (response.getStatus() != 200 || !(response.getEntity() instanceof byte[] data)) {
            Object code = response.getHeaders().getFirst("x-ms-error-code");
            throw new IOException("the blob " + withoutQuery(uri) + " answered " + response.getStatus()
                + (code == null ? "" : " " + code));
        }
        return new ByteArrayInputStream(data);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    /**
     * Downloads {@code uri} to a temporary file within one deadline from the request to the last byte, so a server
     * that stalls after its headers fails the start rather than holding the site. The returned stream deletes the
     * file when closed.
     */
    private InputStream fetch(URI uri) throws IOException {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(uri).timeout(fetchTimeout).GET().build();
        } catch (IllegalArgumentException e) {
            throw new IOException("WEBSITE_RUN_FROM_PACKAGE is not an HTTP URL");
        }
        Path file = Files.createTempFile("floci-az-package", ".zip");
        CompletableFuture<HttpResponse<Path>> download =
            http.sendAsync(request, HttpResponse.BodyHandlers.ofFile(file));
        try {
            HttpResponse<Path> response = download.get(fetchTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                throw new IOException(withoutQuery(uri) + " answered " + response.statusCode());
            }
            return new FilterInputStream(Files.newInputStream(file)) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        Files.deleteIfExists(file);
                    }
                }
            };
        } catch (TimeoutException e) {
            download.cancel(true);
            Files.deleteIfExists(file);
            throw new IOException(withoutQuery(uri) + " did not finish downloading within "
                + fetchTimeout.toSeconds() + " seconds");
        } catch (InterruptedException e) {
            download.cancel(true);
            Files.deleteIfExists(file);
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while fetching " + withoutQuery(uri), e);
        } catch (ExecutionException e) {
            Files.deleteIfExists(file);
            throw new IOException("could not fetch " + withoutQuery(uri) + ": "
                + e.getCause().getClass().getSimpleName());
        } catch (IOException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /**
     * The URL for messages that pages and logs show: its scheme, host, port and path, without the query, which holds
     * a SAS token when there is one, and without user info, which holds a password.
     */
    static String withoutQuery(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        return uri.getScheme() + "://" + host + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
            + (uri.getRawPath() == null ? "" : uri.getRawPath());
    }

    /** A blob floci-az serves: its account, and its path in that account, {@code {container}/{blob}}. */
    record BlobLocation(String account, String path) {
    }
}
