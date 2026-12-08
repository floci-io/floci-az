package io.floci.az.services.web;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The host handler in real mode, with a local HTTP server standing in for the site's container. */
class WebSiteHostHandlerUnitTest {

    private static final CloudProfile PUBLIC = CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD);
    private static final CloudProfile GOV = CloudCatalog.forName("AzureUSGovernment").orElseThrow();
    private static final ArmResourceId ID = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg/providers/Microsoft.Web/sites/shop").orElseThrow();

    private final AtomicReference<String> receivedUri = new AtomicReference<>();
    private final AtomicReference<String> receivedBody = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> receivedHeaders = new AtomicReference<>();

    private HttpServer server;
    private EmulatorConfig config;
    private WebArmService sites;
    private WebSiteRuntimeManager runtime;
    private WebSiteHostHandler handler;

    @BeforeEach
    void startSite() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            receivedUri.set(exchange.getRequestURI().getRawPath() + "?" + exchange.getRequestURI().getRawQuery());
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedHeaders.set(Map.of(
                "forwardedFor", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-For")),
                "forwardedProto", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")),
                "custom", String.valueOf(exchange.getRequestHeaders().getFirst("X-Custom"))));
            byte[] body = "hello from the site".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Site", "shop");
            exchange.sendResponseHeaders(201, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().appService().mocked()).thenReturn(false);
        when(config.services().appService().requestTimeoutSeconds()).thenReturn(5);
        sites = mock(WebArmService.class);
        runtime = mock(WebSiteRuntimeManager.class);
        when(runtime.endpoint(any(), any()))
            .thenReturn(new EndpointInfo("127.0.0.1", server.getAddress().getPort()));
        handler = new WebSiteHostHandler(config, sites, runtime, new WebSiteProxy(config));
    }

    @AfterEach
    void stopSite() {
        server.stop(0);
    }

    private static HostedSite site(String linuxFxVersion, boolean running, Map<String, String> appSettings) {
        return new HostedSite(ID, "shop", "eastus", running, linuxFxVersion, null, appSettings, Map.of());
    }

    private static AzureRequest request(String method, String account, String host, String rawPath,
                                        String rawQuery, String body) {
        HttpHeaders headers = mock(HttpHeaders.class);
        MultivaluedMap<String, String> values = new MultivaluedHashMap<>();
        values.add("X-Custom", "kept");
        values.add("X-Forwarded-For", "203.0.113.9");
        values.add("Host", host);
        when(headers.getRequestHeaders()).thenReturn(values);
        return new AzureRequest(method, account, "appservice", rawPath, headers,
            body == null ? null : new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(),
            Map.of(), null, true, host, "10.1.2.3", rawPath, rawQuery);
    }

    private static String body(Response response) {
        Object entity = response.getEntity();
        return entity instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(entity);
    }

    @Test
    void aRequestToTheSiteHostReachesItsContainerAsSent() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("POST", "shop", "shop.azurewebsites.net",
            "orders/a%2Fb", "q=x%20y&q=z", "{\"n\":1}"));

        assertEquals(201, response.getStatus());
        assertEquals("hello from the site", body(response));
        assertEquals("shop", response.getHeaderString("X-Site"));
        assertEquals("/orders/a%2Fb?q=x%20y&q=z", receivedUri.get());
        assertEquals("{\"n\":1}", receivedBody.get());
        assertEquals(Map.of("forwardedFor", "10.1.2.3", "forwardedProto", "https", "custom", "kept"),
            receivedHeaders.get());
    }

    @Test
    void theRuntimeIsAskedForTheContainerTheSiteSettingsDescribe() {
        HostedSite site = site("DOCKER|hashicorp/http-echo", true, Map.of("WEBSITES_PORT", "5678"));
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site));

        handler.handle(request("GET", "shop", "shop.azurewebsites.localhost", "", null, null));

        WebSiteContainer expected = WebSiteContainer.of(site, "shop.azurewebsites.net").orElseThrow();
        verify(runtime).endpoint(site, expected);
    }

    @Test
    void aGovernmentHostLooksTheSiteUpInItsOwnCloud() {
        when(sites.hostedSite(GOV, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.us", "", null, null));

        assertEquals(201, response.getStatus());
        verify(sites, never()).hostedSite(eq(PUBLIC), any());
    }

    @Test
    void anUnknownSiteOrAKuduHostAnswersNotFound() {
        when(sites.hostedSite(any(), any())).thenReturn(Optional.empty());

        Response unknown = handler.handle(request("GET", "nosuch", "nosuch.azurewebsites.net", "", null, null));
        Response kudu = handler.handle(request("GET", "shop.scm", "shop.scm.azurewebsites.net", "", null, null));

        assertEquals(404, unknown.getStatus());
        assertThat(body(unknown), containsString("404 Web Site not found."));
        assertEquals(404, kudu.getStatus());
        verify(sites, never()).hostedSite(any(), eq("shop.scm"));
    }

    @Test
    void aDisabledSiteAnswersStopped() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", false, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(403, response.getStatus());
        assertThat(body(response), containsString("This web app is stopped."));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void aCodeSiteOrABadPortIsUnavailableWithTheReason() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("PYTHON|3.12", true, Map.of())));
        Response code = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));
        when(sites.hostedSite(PUBLIC, "shop"))
            .thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of("WEBSITES_PORT", "abc"))));
        Response port = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, code.getStatus());
        assertThat(body(code), containsString("PYTHON|3.12"));
        assertEquals(503, port.getStatus());
        assertThat(body(port), containsString("WEBSITES_PORT"));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void mockedModeStartsNoContainer() {
        when(config.services().appService().mocked()).thenReturn(true);
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, response.getStatus());
        assertThat(body(response), containsString("mocked"));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void aContainerThatFailsToStartAnswersUnavailable() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));
        when(runtime.endpoint(any(), any())).thenThrow(new IllegalStateException("pull access denied"));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, response.getStatus());
        assertThat(body(response), containsString("pull access denied"));
    }

    @Test
    void aContainerThatStopsAnsweringIsABadGateway() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));
        server.stop(0);

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(502, response.getStatus());
    }
}
