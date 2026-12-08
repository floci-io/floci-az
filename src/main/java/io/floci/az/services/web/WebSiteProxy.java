package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Forwards a request made to a site's host to the site's container, over HTTP/1.1, as App Service's front end does:
 * the path and query as the client sent them, the client's headers, and {@code X-Forwarded-For} and
 * {@code X-Forwarded-Proto} naming the client and the scheme it used.
 */
@ApplicationScoped
public class WebSiteProxy {

    private static final Logger LOG = Logger.getLogger(WebSiteProxy.class);

    private static final Set<String> HOP_BY_HOP = Set.of(
        "connection", "content-length", "expect", "host", "keep-alive", "proxy-authenticate",
        "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");

    /** Headers the proxy sets itself; a client's own values are not passed on. */
    private static final Set<String> FORWARDING = Set.of("x-forwarded-for", "x-forwarded-proto");

    private final HttpClient httpClient;
    private final Duration timeout;

    @Inject
    public WebSiteProxy(EmulatorConfig config) {
        this.timeout = Duration.ofSeconds(config.services().appService().requestTimeoutSeconds());
        // HTTP/1.1: the JDK's HTTP_2 sends "Upgrade: h2c" on cleartext, which servers with an upgrade listener treat
        // as an upgrade and drop. The connect timeout is short: the container was found listening just before.
        this.httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    public Response proxy(AzureRequest request, EndpointInfo endpoint) {
        String query = request.rawQuery() == null || request.rawQuery().isEmpty() ? "" : "?" + request.rawQuery();
        // rawPath has lost only its first slash, so //path reaches the container as //path.
        String path = request.rawPath() == null ? "" : request.rawPath();
        try {
            URI target = URI.create("http://" + endpoint.host() + ":" + endpoint.port() + "/" + path + query);
            byte[] body = request.bodyStream() == null ? new byte[0] : request.bodyStream().readAllBytes();
            HttpRequest.Builder outgoing = HttpRequest.newBuilder(target)
                .timeout(timeout)
                .method(request.method(), body.length == 0
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body));
            if (request.headers() != null) {
                request.headers().getRequestHeaders().forEach((name, values) -> {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (!HOP_BY_HOP.contains(lower) && !FORWARDING.contains(lower)) {
                        values.forEach(value -> outgoing.header(name, value));
                    }
                });
            }
            if (request.remoteAddress() != null) {
                outgoing.header("X-Forwarded-For", request.remoteAddress());
            }
            outgoing.header("X-Forwarded-Proto", request.secure() ? "https" : "http");

            HttpResponse<byte[]> backend = send(outgoing.build());
            Response.ResponseBuilder response = Response.status(backend.statusCode()).entity(backend.body());
            backend.headers().map().forEach((name, values) -> {
                if (!HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                    values.forEach(value -> response.header(name, value));
                }
            });
            return response.build();
        } catch (HttpTimeoutException | TimeoutException e) {
            return WebSiteHostHandler.errorPage(504, "504 Gateway Timeout",
                "The site did not answer within " + timeout.toSeconds() + " seconds.");
        } catch (IOException e) {
            LOG.debugv(e, "App Service site request to {0}:{1} failed", endpoint.host(), endpoint.port());
            return WebSiteHostHandler.errorPage(502, "502 Bad Gateway", "The site's container did not answer.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return WebSiteHostHandler.errorPage(502, "502 Bad Gateway", "The request to the site was interrupted.");
        }
    }

    /**
     * The container's whole response, within the timeout. The request's own timeout ends when the response headers
     * arrive, so a body that stalls after them is bounded here, and the exchange is cancelled when the time runs out.
     */
    private HttpResponse<byte[]> send(HttpRequest outgoing)
        throws IOException, InterruptedException, TimeoutException {
        CompletableFuture<HttpResponse<byte[]>> pending =
            httpClient.sendAsync(outgoing, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException(e.getCause());
        }
    }
}
