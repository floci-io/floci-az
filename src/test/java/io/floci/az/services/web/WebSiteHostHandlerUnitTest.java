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
import io.floci.az.services.web.WebSiteRuntimeManager.Launch;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    private WebSiteKuduService kudu;
    private WebSiteHostHandler handler;

    @BeforeEach
    void startSite() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stall", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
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
            .thenReturn(Optional.of(new EndpointInfo("127.0.0.1", server.getAddress().getPort())));
        kudu = mock(WebSiteKuduService.class);
        handler = new WebSiteHostHandler(config, sites, runtime, new WebSiteProxy(config), kudu);
    }

    @AfterEach
    void stopSite() {
        server.stop(0);
    }

    private static HostedSite site(String linuxFxVersion, boolean running, Map<String, String> appSettings) {
        return new HostedSite(ID, "shop", "eastus", running, false, false, linuxFxVersion, null, appSettings, Map.of(),
            null);
    }

    private static HostedSite site(String linuxFxVersion, boolean running, boolean httpsOnly) {
        return new HostedSite(ID, "shop", "eastus", running, httpsOnly, false, linuxFxVersion, null, Map.of(),
            Map.of(), null);
    }

    private static AzureRequest request(String method, String account, String host, String rawPath,
                                        String rawQuery, String body) {
        return request(method, account, host, rawPath, rawQuery, body, true);
    }

    private static AzureRequest request(String method, String account, String host, String rawPath,
                                        String rawQuery, String body, boolean secure) {
        HttpHeaders headers = mock(HttpHeaders.class);
        MultivaluedMap<String, String> values = new MultivaluedHashMap<>();
        values.add("X-Custom", "kept");
        values.add("X-Forwarded-For", "203.0.113.9");
        values.add("Host", host);
        when(headers.getRequestHeaders()).thenReturn(values);
        return new AzureRequest(method, account, "appservice", rawPath, headers,
            body == null ? null : new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(),
            Map.of(), null, secure, host, "10.1.2.3", rawPath, rawQuery, host + ":4577");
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

        WebSiteContainer expected = WebSiteContainer.of(site, "shop.azurewebsites.net");
        assertEquals(Optional.of(new Launch(site, expected)), launchAskedFor());
    }

    /** The site as the runtime reads it again under the site's lock. */
    @SuppressWarnings("unchecked")
    private Optional<Launch> launchAskedFor() {
        ArgumentCaptor<Supplier<Optional<Launch>>> current = ArgumentCaptor.forClass(Supplier.class);
        verify(runtime).endpoint(eq(ID), current.capture());
        return current.getValue().get();
    }

    @Test
    void aSiteDeletedWhileTheRequestWaitedIsReadAgainUnderTheLock() {
        when(sites.hostedSite(PUBLIC, "shop"))
            .thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())), Optional.empty());

        handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(Optional.empty(), launchAskedFor());
    }

    @Test
    void aNameTakenByAnotherSiteWhileTheRequestWaitedIsNotTheSiteToStart() {
        ArmResourceId other = ArmResourceId.parse(
            "/subscriptions/sub/resourceGroups/rg2/providers/Microsoft.Web/sites/shop").orElseThrow();
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())),
            Optional.of(new HostedSite(other, "shop", "eastus", true, false, false, "DOCKER|nginx", null, Map.of(),
                Map.of(), null)));

        handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(Optional.empty(), launchAskedFor());
    }

    @Test
    void aSiteThatChangedWhileTheRequestWaitedIsAnsweredAsItIsNow() {
        when(sites.hostedSite(PUBLIC, "shop"))
            .thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())), Optional.empty());
        when(runtime.endpoint(any(), any())).thenReturn(Optional.empty());

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(404, response.getStatus());
    }

    @Test
    void aSiteThatKeepsChangingIsUnavailable() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));
        when(runtime.endpoint(any(), any())).thenReturn(Optional.empty());

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, response.getStatus());
        assertThat(body(response), containsString("changed"));
    }

    @Test
    void aLocalhostHostFindsASiteInAnotherCloud() {
        when(sites.hostedSite(GOV, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.localhost", "", null, null));

        assertEquals(201, response.getStatus());
        assertThat(launchAskedFor().orElseThrow().container().environment(),
            hasItem("WEBSITE_HOSTNAME=shop.azurewebsites.us"));
    }

    @Test
    void anHttpsOnlySiteRedirectsPlainHttpWhenTlsIsOn() {
        when(config.tls().enabled()).thenReturn(true);
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, true)));

        Response plain = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "a/b", "x=1", null, false));
        Response secure = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "a/b", "x=1", null, true));

        assertEquals(301, plain.getStatus());
        assertEquals("https://shop.azurewebsites.net:4577/a/b?x=1", plain.getHeaderString("Location"));
        assertEquals(201, secure.getStatus());
    }

    @Test
    void anHttpsOnlySiteServesPlainHttpWhenTlsIsOff() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, true)));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null, false));

        assertEquals(201, response.getStatus());
    }

    /** The JDK's HttpServer refuses {@code //twice}, so a bare socket reads the request line the container gets. */
    @Test
    void aPathKeepsItsRepeatedSlashes() throws Exception {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));
        try (ServerSocket container = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            when(runtime.endpoint(any(), any()))
                .thenReturn(Optional.of(new EndpointInfo("127.0.0.1", container.getLocalPort())));
            CompletableFuture<String> requestLine = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = container.accept()) {
                    String line = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.US_ASCII)).readLine();
                    socket.getOutputStream().write(
                        "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return line;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            handler.handle(request("GET", "shop", "shop.azurewebsites.net", "/twice", null, null));

            assertEquals("GET //twice HTTP/1.1", requestLine.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aResponseBodyThatStallsTimesOut() {
        when(config.services().appService().requestTimeoutSeconds()).thenReturn(1);
        handler = new WebSiteHostHandler(config, sites, runtime, new WebSiteProxy(config), kudu);
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "stall", null, null));

        assertEquals(504, response.getStatus());
    }

    @Test
    void aGovernmentHostLooksTheSiteUpInItsOwnCloud() {
        when(sites.hostedSite(GOV, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.us", "", null, null));

        assertEquals(201, response.getStatus());
        verify(sites, never()).hostedSite(eq(PUBLIC), any());
    }

    @Test
    void anUnknownSiteOrItsKuduHostOrAnotherSubDomainAnswersNotFound() {
        when(sites.hostedSite(any(), any())).thenReturn(Optional.empty());

        Response unknown = handler.handle(request("GET", "nosuch", "nosuch.azurewebsites.net", "", null, null));
        Response unknownKudu = handler.handle(request("GET", "nosuch.scm", "nosuch.scm.azurewebsites.net", "", null,
            null));
        Response nested = handler.handle(request("GET", "a.b.scm", "a.b.scm.azurewebsites.net", "", null, null));
        Response other = handler.handle(request("GET", "shop.ftp", "shop.ftp.azurewebsites.net", "", null, null));

        assertEquals(404, unknown.getStatus());
        assertThat(body(unknown), containsString("404 Web Site not found."));
        assertEquals(404, unknownKudu.getStatus());
        assertEquals(404, nested.getStatus());
        assertEquals(404, other.getStatus());
        verify(sites, never()).hostedSite(any(), eq("shop.scm"));
        verify(sites, never()).hostedSite(any(), eq("a.b"));
        verify(kudu, never()).handle(any(), any(), any());
    }

    @Test
    void aSitesKuduHostIsServedByKuduWithItsCloudsSuffix() {
        HostedSite site = site("NODE|20-lts", true, Map.of());
        when(sites.hostedSite(GOV, "shop")).thenReturn(Optional.of(site));
        when(kudu.handle(any(), eq(site), eq("azurewebsites.us"))).thenReturn(Response.ok("kudu").build());

        Response response = handler.handle(request("GET", "shop.scm", "shop.scm.azurewebsites.us", "api/deployments",
            null, null));

        assertEquals(200, response.getStatus());
        assertEquals("kudu", response.getEntity());
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void aDisabledSiteAnswersStopped() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("DOCKER|nginx", false, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(403, response.getStatus());
        assertThat(body(response), containsString("This web app is stopped."));
        verify(runtime, never()).endpoint(any(), any());
        verify(runtime).stop(ID);
    }

    @Test
    void aCodeSiteWithNothingDeployedAnswersThePlaceholderPage() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("PYTHON|3.12", true, Map.of())));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(200, response.getStatus());
        assertThat(body(response), containsString("waiting for your content"));
        assertThat(body(response), containsString("shop.scm.azurewebsites.net"));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void aCodeSiteRunsItsActiveDeployment() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(new HostedSite(ID, "shop", "eastus", true,
            false, false, "NODE|20-lts", null, Map.of(), Map.of(), "d1")));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(201, response.getStatus());
        WebSiteContainer container = launchAskedFor().orElseThrow().container();
        assertEquals("node:20-slim", container.image());
        assertEquals("d1", container.deploymentId());
    }

    @Test
    void aFunctionAppsCodeSiteIsNotServedOnItsHostname() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(new HostedSite(ID, "shop", "eastus", true,
            false, true, "NODE|20", null, Map.of(), Map.of(), "d1")));

        Response response = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, response.getStatus());
        assertThat(body(response), containsString("Function App"));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void anUnsupportedStackOrABadPortIsUnavailableWithTheReason() {
        when(sites.hostedSite(PUBLIC, "shop")).thenReturn(Optional.of(site("PHP|8.3", true, Map.of())));
        Response code = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));
        when(sites.hostedSite(PUBLIC, "shop"))
            .thenReturn(Optional.of(site("DOCKER|nginx", true, Map.of("WEBSITES_PORT", "abc"))));
        Response port = handler.handle(request("GET", "shop", "shop.azurewebsites.net", "", null, null));

        assertEquals(503, code.getStatus());
        assertThat(body(code), containsString("PHP|8.3"));
        assertEquals(503, port.getStatus());
        assertThat(body(port), containsString("WEBSITES_PORT"));
        verify(runtime, never()).endpoint(any(), any());
        verify(runtime, times(2)).stop(ID);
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
