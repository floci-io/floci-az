package io.floci.az.services.apim;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.ForwardedHeaders;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.services.containerapps.ContainerAppsHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@ApplicationScoped
public class ApiManagementProxy {

    private final HttpClient httpClient;
    private final ContainerAppsHandler containerApps;

    @Inject
    public ApiManagementProxy(ContainerAppsHandler containerApps) {
        this.httpClient = HttpClient.newHttpClient();
        this.containerApps = containerApps;
    }

    public Response invoke(AzureRequest request, ProxyRequest proxyRequest) {
        if (proxyRequest.serviceUrl() != null) {
            return proxy(request, proxyRequest);
        }
        return noBackend(proxyRequest);
    }

    // Emulator choice: what the real gateway answers when an API has neither a serviceUrl nor a
    // set-backend-service policy is not documented in any reference we can check, so the request fails
    // as a server-side configuration error rather than inventing a success. Use a return-response
    // policy to mock an API without a backend.
    private Response noBackend(ProxyRequest proxyRequest) {
        return ArmErrors.error(500, "BackendNotConfigured",
                "API '" + proxyRequest.apiId() + "' in service '" + proxyRequest.serviceName()
                        + "' has no backend: set properties.serviceUrl, add a set-backend-service policy,"
                        + " or answer with a return-response policy.");
    }

    private Response proxy(AzureRequest request, ProxyRequest proxyRequest) {
        try {
            String target = proxyRequest.serviceUrl().replaceAll("/+$", "") + "/"
                    + trimSlashes(proxyRequest.backendPath()) + queryString(proxyRequest.queryParams());
            byte[] body = request.bodyStream() == null ? new byte[0] : request.bodyStream().readAllBytes();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target))
                    .method(request.method(), body.length == 0
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(body));
            String contentType = firstHeader(request, "Content-Type");
            if (contentType != null) {
                builder.header("Content-Type", contentType);
            }
            proxyRequest.headers().forEach(builder::header);
            HttpRequest outgoing = builder.build();
            Optional<Response> app = containerApps.sendToIngress(outgoing.uri().getHost(),
                    ingressRequest(outgoing, body, proxyRequest.queryParams()));
            if (app.isPresent()) {
                return gatewayResponse(app.get().getStatus(), app.get().getStringHeaders(), app.get().getEntity(),
                        proxyRequest);
            }
            HttpResponse<byte[]> response = httpClient.send(outgoing, HttpResponse.BodyHandlers.ofByteArray());
            return gatewayResponse(response.statusCode(), response.headers().map(), response.body(), proxyRequest);
        } catch (Exception e) {
            return Response.status(502).entity(Map.of("error", Map.of(
                    "code", "BackendUnavailable",
                    "message", e.getMessage() == null ? "Backend unavailable" : e.getMessage()
            ))).build();
        }
    }

    /**
     * {@code outgoing} as the ingress of a Container App receives it. It has no remote address: the gateway is a
     * caller from outside the app's environment, which internal ingress refuses.
     */
    private static AzureRequest ingressRequest(HttpRequest outgoing, byte[] body, Map<String, String> queryParams) {
        Map<String, String> headers = new LinkedHashMap<>();
        outgoing.headers().map().forEach((name, values) -> headers.put(name, values.getLast()));
        Map<String, List<String>> query = new LinkedHashMap<>();
        queryParams.forEach((name, value) -> query.put(name, Collections.singletonList(value)));
        URI uri = outgoing.uri();
        return new AzureRequest(outgoing.method(), uri.getHost(), "containerapps", uri.getPath(),
                new SyntheticHttpHeaders(headers), new ByteArrayInputStream(body), queryParams, query, null,
                "https".equalsIgnoreCase(uri.getScheme()), uri.getHost(), null, uri.getRawPath(), uri.getRawQuery());
    }

    private static Response gatewayResponse(int status, Map<String, List<String>> backendHeaders, Object body,
                                            ProxyRequest proxyRequest) {
        Map<String, List<String>> headers = ForwardedHeaders.ofResponse(backendHeaders);
        for (ResponseHeaderAction action : proxyRequest.responseHeaders()) {
            action.applyTo(headers);
        }
        Response.ResponseBuilder out = Response.status(status).entity(body);
        headers.forEach((name, values) -> values.forEach(value -> out.header(name, value)));
        return out.build();
    }

    private static String queryString(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        List<String> pairs = new ArrayList<>();
        params.forEach((k, v) -> pairs.add(encode(k) + "=" + encode(v)));
        return "?" + String.join("&", pairs);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String firstHeader(AzureRequest request, String name) {
        if (request.headers() == null) {
            return null;
        }
        return request.headers().getHeaderString(name);
    }

    private static String trimSlashes(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("^/+", "").replaceAll("/+$", "");
    }

    public record ProxyRequest(String serviceName, String apiId, String gatewayPath, String backendPath,
                               String operationId, String serviceUrl, Map<String, String> headers,
                               Map<String, String> queryParams, List<ResponseHeaderAction> responseHeaders) {
    }

    /**
     * An {@code <outbound>} set-header policy, applied to the backend's response headers before they reach the
     * caller: {@code override} replaces, {@code skip} keeps an existing header, {@code append} adds its values and
     * {@code delete} removes the header. Each {@code <value>} element is one header value, so a policy can set
     * several (two {@code Set-Cookie} lines, for example).
     */
    public record ResponseHeaderAction(String name, String existsAction, List<String> values) {

        public ResponseHeaderAction {
            values = List.copyOf(values);
        }

        void applyTo(Map<String, List<String>> headers) {
            switch (existsAction) {
                case "delete" -> headers.remove(name);
                case "skip" -> {
                    if (!headers.containsKey(name) && !values.isEmpty()) {
                        headers.put(name, new ArrayList<>(values));
                    }
                }
                case "append" -> {
                    if (!values.isEmpty()) {
                        headers.computeIfAbsent(name, k -> new ArrayList<>()).addAll(values);
                    }
                }
                default -> {
                    if (!values.isEmpty()) {
                        headers.put(name, new ArrayList<>(values));
                    }
                }
            }
        }
    }
}
