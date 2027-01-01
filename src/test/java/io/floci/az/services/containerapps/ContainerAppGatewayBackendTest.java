package io.floci.az.services.containerapps;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.testing.ContainerAppsContainersProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * An API Management backend that names a Container App by its ingress FQDN, which no DNS resolves. An in-process
 * {@link HttpServer} stands in for the app's replica and answers with what it received.
 */
@QuarkusTest
@TestProfile(ContainerAppsContainersProfile.class)
class ContainerAppGatewayBackendTest {

    private static final String GROUP = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-gateway";
    private static final String ENVIRONMENT = GROUP + "/providers/Microsoft.App/managedEnvironments/cae-gateway";
    private static final String APP = GROUP + "/providers/Microsoft.App/containerApps/web";
    private static final String APPS_API = "?api-version=2025-07-01";
    private static final String SERVICE = GROUP + "/providers/Microsoft.ApiManagement/service/gateway-apim";
    private static final String APIM_API = "?api-version=2024-05-01";
    private static final String GATEWAY = "/devstoreaccount1-apim/gateway-apim";

    @InjectMock
    ContainerAppRuntimeManager runtimeManager;

    private HttpServer replica;
    private String fqdn;

    @BeforeEach
    void setUp() throws IOException {
        given().post("/_floci/state/reset").then().statusCode(200);
        replica = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        replica.createContext("/", ContainerAppGatewayBackendTest::echo);
        replica.start();
        when(runtimeManager.endpoint(any(), any())).thenReturn(Optional.of(
                new ContainerLifecycleManager.EndpointInfo("127.0.0.1", replica.getAddress().getPort())));

        put(ENVIRONMENT + APPS_API, "{\"location\":\"eastus\",\"properties\":{}}");
        fqdn = createApp(true);
        put(SERVICE + APIM_API, """
                {"location": "eastus", "properties": {"publisherEmail": "a@b.c", "publisherName": "unit"}}""");
    }

    @AfterEach
    void tearDown() {
        replica.stop(0);
    }

    @Test
    void anApiServiceUrlReachesTheApp() {
        createApi("https://" + fqdn + "/base");

        given().contentType("text/plain").body("hello").queryParam("q", "a b&c")
                .when().post(GATEWAY + "/web/orders/42")
                .then().statusCode(201)
                .header("X-Method", equalTo("POST"))
                .header("X-Target", equalTo("/base/orders/42?q=a+b%26c"))
                .header("X-Request-Type", equalTo("text/plain"))
                .body(equalTo("hello"));
    }

    @Test
    void aBackendResourceReachesTheApp() {
        createApi(null);
        put(SERVICE + "/backends/app" + APIM_API, """
                {"properties": {"protocol": "http", "url": "https://%s"}}""".formatted(fqdn));
        putPolicy("<inbound><set-backend-service backend-id=\"app\" /></inbound>");

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(201).header("X-Target", equalTo("/orders"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://%s", "https://%s:443", "http://%s", "http://%s:4577"})
    void aPolicyBaseUrlReachesTheAppWithAnySchemeAndPort(String baseUrl) {
        createApi("https://example.invalid");
        putPolicy("<inbound><set-backend-service base-url=\"%s\" /></inbound>"
                .formatted(baseUrl.formatted(fqdn.toUpperCase(Locale.ROOT))));

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(201).header("X-Target", equalTo("/orders"));
    }

    @Test
    void policiesShapeTheRequestToTheAppAndItsResponse() {
        createApi("https://" + fqdn);
        putPolicy("""
                <inbound>
                  <rewrite-uri template="/v2/orders" />
                  <set-header name="X-Tenant" exists-action="override"><value>contoso</value></set-header>
                  <set-query-parameter name="page" exists-action="override"><value>2</value></set-query-parameter>
                </inbound>
                <outbound>
                  <set-header name="X-Method" exists-action="delete" />
                  <set-header name="X-Gateway" exists-action="override"><value>apim</value></set-header>
                </outbound>
                """);

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(201)
                .header("X-Target", equalTo("/v2/orders?page=2"))
                .header("X-Tenant-Seen", equalTo("contoso"))
                .header("X-Gateway", equalTo("apim"))
                .header("X-Method", nullValue());
    }

    @Test
    void aRewriteTemplatesQueryReachesTheApp() {
        createApi("https://" + fqdn);
        putPolicy("<inbound><rewrite-uri template=\"/v2/orders?source=gateway&amp;debug\" /></inbound>");

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(201).header("X-Target", equalTo("/v2/orders?source=gateway&debug"));
    }

    @Test
    void aHeaderTheAppsConnectionHeaderNamesStaysBehind() {
        createApi("https://" + fqdn);

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(201).header("X-Method", equalTo("GET")).header("X-Hop", nullValue());
    }

    @Test
    void anInternalAppWithoutAnActiveRevisionIsNotFoundForTheGateway() {
        createApp(false);
        createApi("https://" + fqdn);
        String revision = given().when().get(APP + APPS_API).then().statusCode(200)
                .extract().path("properties.latestRevisionName");
        given().when().post(APP + "/revisions/" + revision + "/deactivate" + APPS_API).then().statusCode(200);

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void anAppWithInternalIngressIsNotFoundForTheGateway() {
        createApp(false);
        createApi("https://" + fqdn);

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void aHostThatIsNoAppsFqdnKeepsItsBadGateway() {
        createApi("https://other." + fqdn.substring(fqdn.indexOf('.') + 1));

        given().when().get(GATEWAY + "/web/orders")
                .then().statusCode(502).body("error.code", equalTo("BackendUnavailable"));
    }

    private static String createApp(boolean external) {
        put(APP + APPS_API, """
                {"location": "eastus", "properties": {
                  "environmentId": "%s",
                  "configuration": {"ingress": {"external": %s, "targetPort": 8080}},
                  "template": {"containers": [{"name": "web", "image": "example/web:v1"}]}
                }}""".formatted(ENVIRONMENT, external));
        return given().when().get(APP + APPS_API).then().statusCode(200)
                .extract().path("properties.configuration.ingress.fqdn");
    }

    private static void createApi(String serviceUrl) {
        put(SERVICE + "/apis/web" + APIM_API, """
                {"properties": {"displayName": "web", "path": "web"%s}}"""
                .formatted(serviceUrl == null ? "" : ", \"serviceUrl\": \"" + serviceUrl + "\""));
    }

    private static void putPolicy(String sections) {
        String xml = "<policies>" + sections.replace("\n", " ") + "</policies>";
        put(SERVICE + "/apis/web/policies/policy" + APIM_API,
                "{\"properties\": {\"format\": \"rawxml\", \"value\": \"" + xml.replace("\"", "\\\"") + "\"}}");
    }

    private static void put(String path, String body) {
        given().contentType("application/json").body(body).when().put(path)
                .then().statusCode(anyOf(is(200), is(201)));
    }

    private static void echo(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String tenant = exchange.getRequestHeaders().getFirst("X-Tenant");
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        exchange.getResponseHeaders().add("Connection", "X-Hop");
        exchange.getResponseHeaders().add("X-Hop", "replica");
        exchange.getResponseHeaders().add("X-Method", exchange.getRequestMethod());
        exchange.getResponseHeaders().add("X-Target", exchange.getRequestURI().toString());
        exchange.getResponseHeaders().add("X-Tenant-Seen", tenant == null ? "none" : tenant);
        exchange.getResponseHeaders().add("X-Request-Type", contentType == null ? "none"
                : contentType.split(";")[0].toLowerCase(Locale.ROOT));
        byte[] answer = body.length == 0 ? "empty".getBytes(StandardCharsets.UTF_8) : body;
        exchange.sendResponseHeaders(201, answer.length);
        exchange.getResponseBody().write(answer);
        exchange.close();
    }
}
