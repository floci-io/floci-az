package io.floci.az.services.search;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchSolrSchema.VectorField;
import io.floci.az.services.search.SearchVectorizer.Input;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Turning the text or image of a vector query into a vector: the mock, and a custom Web API on a local server. */
@DisplayName("Azure AI Search: query vectorizers")
class SearchVectorizerTest {

    private static final VectorField FIELD = new VectorField("v", "_vec_v", 4, "Edm.Single", "cosine", "p", true,
            false);

    private final EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
    private final SearchVectorizer vectorizer = new SearchVectorizer(config);
    private final List<String> received = new ArrayList<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void startAnEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/embed", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                received.add(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("api-key")
                        + " " + new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            answer(exchange, 200, "{\"values\": [{\"recordId\": \"0\", \"data\": {\"vector\": [0.5, -0.5, 1, 0]}}]}");
        });
        server.createContext("/short", exchange -> answer(exchange, 200,
                "{\"values\": [{\"recordId\": \"0\", \"data\": {\"vector\": [1, 0]}}]}"));
        server.createContext("/denied", exchange -> answer(exchange, 401, "{}"));
        server.createContext("/stalled", exchange -> {
            // The headers arrive at once; the body never ends.
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"values\": [".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.createContext("/infinite", exchange -> answer(exchange, 200,
                "{\"values\": [{\"recordId\": \"0\", \"data\": {\"vector\": [1e999, 0, 0, 0]}}]}"));
        server.createContext("/image.png", exchange -> answer(exchange, 200, "not really a png"));
        server.createContext("/moved", exchange -> {
            exchange.getResponseHeaders().add("Location", "/image.png");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        // The endpoint is on loopback, which image URLs reach only when allowed.
        Mockito.when(config.services().search().vectorizer().allowPrivateImageUrls()).thenReturn(true);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopTheEndpoint() {
        server.stop(0);
    }

    private static void answer(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, Object> definition(Map<String, Object> vectorizer) {
        return Map.of("name", "v", "vectorSearch", Map.of(
                "algorithms", List.of(Map.of("name", "a", "kind", "hnsw")),
                "profiles", List.of(Map.of("name", "p", "algorithm", "a", "vectorizer", "z"),
                        Map.of("name", "bare", "algorithm", "a")),
                "vectorizers", List.of(vectorizer)));
    }

    private static Map<String, Object> customWebApi(String uri) {
        return Map.of("name", "z", "kind", "customWebApi", "customWebApiParameters",
                Map.of("uri", uri, "httpMethod", "put", "httpHeaders", Map.of("api-key", "secret")));
    }

    private static Map<String, Object> mocked(String kind) {
        return Map.of("name", "z", "kind", kind, kind + "Parameters", Map.of("modelName", "m"));
    }

    private static double length(List<Number> vector) {
        return Math.sqrt(vector.stream().mapToDouble(n -> n.doubleValue() * n.doubleValue()).sum());
    }

    private static double cosine(List<Number> a, List<Number> b) {
        double dot = 0;
        for (int i = 0; i < a.size(); i++) {
            dot += a.get(i).doubleValue() * b.get(i).doubleValue();
        }
        return dot / (length(a) * length(b));
    }

    @Test
    void theMockGivesTheSameTextTheSameUnitVectorAndTextsSharingWordsLieCloser() {
        VectorField wide = new VectorField("v", "_vec_v", 64, "Edm.Single", "cosine", "p", true, false);
        Map<String, Object> definition = definition(mocked("azureOpenAI"));
        List<Number> apple = vectorizer.embed(definition, wide, new Input("text", "red apple"));
        assertThat(apple, hasSize(64));
        assertThat(length(apple), closeTo(1, 1e-9));
        assertThat(vectorizer.embed(definition, wide, new Input("text", "Red, APPLE!")), equalTo(apple));
        List<Number> close = vectorizer.embed(definition, wide, new Input("text", "green apple"));
        List<Number> far = vectorizer.embed(definition, wide, new Input("text", "quiet harbour"));
        assertThat(cosine(apple, close), greaterThan(cosine(apple, far)));
        // Images are hashed from their bytes: inline or downloaded.
        Map<String, Object> vision = definition(mocked("aiServicesVision"));
        List<Number> image = vectorizer.embed(vision, wide, new Input("imageBinary", "bm90IHJlYWxseSBhIHBuZw=="));
        assertThat(vectorizer.embed(vision, wide, new Input("imageUrl", base + "/image.png")), equalTo(image));
        assertThat(vectorizer.embed(vision, wide, new Input("imageUrl", base + "/moved")), equalTo(image));
        assertThat(image, not(equalTo(apple)));
    }

    @Test
    void aCustomWebApiIsCalledWithTheDocumentedPayloadAndItsVectorIsUsed() {
        List<Number> vector = vectorizer.embed(definition(customWebApi(base + "/embed")), FIELD,
                new Input("text", "hello"));
        assertThat(vector, contains(0.5, -0.5, 1.0, 0.0));
        vectorizer.embed(definition(customWebApi(base + "/embed")), FIELD, new Input("imageBinary", "AAEC"));
        vectorizer.embed(definition(customWebApi(base + "/embed")), FIELD, new Input("imageUrl", "https://x/y.png"));
        assertThat(received, contains(
                "PUT secret {\"values\":[{\"recordId\":\"0\",\"data\":{\"text\":\"hello\"}}]}",
                "PUT secret {\"values\":[{\"recordId\":\"0\",\"data\":{\"imageBinary\":{\"data\":\"AAEC\"}}}]}",
                "PUT secret {\"values\":[{\"recordId\":\"0\",\"data\":{\"imageUrl\":\"https://x/y.png\"}}]}"));
    }

    @Test
    void anEndpointThatFailsIsAzuresBadGateway() {
        Refused denied = assertThrows(Refused.class, () -> vectorizer.embed(definition(customWebApi(base
                + "/denied")), FIELD, new Input("text", "hello")));
        assertThat(denied.response().getStatus(), equalTo(502));
        assertThat(String.valueOf(denied.response().getEntity()), containsString("Could not complete vectorization"
                + " action. The vectorization endpoint returned status code '401' (Unauthorized)."));
        Refused unreachable = assertThrows(Refused.class, () -> vectorizer.embed(definition(customWebApi(
                "http://127.0.0.1:1/none")), FIELD, new Input("text", "hello")));
        assertThat(unreachable.response().getStatus(), equalTo(502));
        Refused wrongSize = assertThrows(Refused.class, () -> vectorizer.embed(definition(customWebApi(base
                + "/short")), FIELD, new Input("text", "hello")));
        assertThat(String.valueOf(wrongSize.response().getEntity()), containsString("2 dimensions"));
    }

    @Test
    void whatAnIndexOrEndpointGetsWrongIsABadGatewayNotACrash() {
        Map<String, Object> badHeader = Map.of("name", "z", "kind", "customWebApi", "customWebApiParameters",
                Map.of("uri", base + "/embed", "httpHeaders", Map.of("Host", "elsewhere")));
        Refused hidden = assertThrows(Refused.class, () -> vectorizer.embed(definition(
                customWebApi("http:no-host?code=hunter2")), FIELD, new Input("text", "hello")));
        assertThat(String.valueOf(hidden.response().getEntity()), not(containsString("hunter2")));
        for (Map<String, Object> broken : List.of(badHeader, customWebApi("http:no-host"),
                customWebApi(base + "/infinite"),
                Map.<String, Object>of("name", "z", "kind", "openAICompatible", "openAICompatibleParameters",
                        Map.of("uri", base + "/embed", "modelName", 5)))) {
            Refused refused = assertThrows(Refused.class, () -> vectorizer.embed(definition(broken), FIELD,
                    new Input("text", "hello")), broken.toString());
            assertThat(refused.response().getStatus(), equalTo(502));
        }
        // An endpoint that sends its headers and stalls is given up on at the vectorizer's timeout.
        Map<String, Object> stalled = Map.of("name", "z", "kind", "customWebApi", "customWebApiParameters",
                Map.of("uri", base + "/stalled", "timeout", "PT1S"));
        long started = System.nanoTime();
        Refused late = assertThrows(Refused.class, () -> vectorizer.embed(definition(stalled), FIELD,
                new Input("text", "hello")));
        assertThat(late.response().getStatus(), equalTo(502));
        assertThat(String.valueOf(late.response().getEntity()), containsString("did not answer within 1 seconds"));
        assertThat(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 5, equalTo(true));
        Refused noHost = assertThrows(Refused.class, () -> vectorizer.embed(definition(mocked("aml")), FIELD,
                new Input("imageUrl", "http:foo")));
        assertThat(noHost.response().getStatus(), equalTo(400));
        assertThat(SearchVectorizer.duration("PT-5S"), equalTo(Duration.ofSeconds(1)));
        assertThat(SearchVectorizer.duration("PT10H"), equalTo(SearchVectorizer.MAX_TIMEOUT));
        assertThat(SearchVectorizer.duration("soon"), equalTo(Duration.ofSeconds(30)));
    }

    @Test
    void anImageUrlReachesOnlyPublicAddressesUnlessPrivateOnesAreAllowed() throws Exception {
        Mockito.when(config.services().search().vectorizer().allowPrivateImageUrls()).thenReturn(false);
        Refused local = assertThrows(Refused.class, () -> vectorizer.embed(definition(mocked("aiServicesVision")),
                FIELD, new Input("imageUrl", base + "/image.png")));
        assertThat(local.response().getStatus(), equalTo(400));
        assertThat(String.valueOf(local.response().getEntity()), containsString("allow-private-image-urls"));
        for (String address : List.of("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254",
                "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1")) {
            assertThat(address, SearchVectorizer.publicAddress(InetAddress.getByName(address)), equalTo(false));
        }
        for (String address : List.of("8.8.8.8", "100.128.0.1", "2606:4700::1111")) {
            assertThat(address, SearchVectorizer.publicAddress(InetAddress.getByName(address)), equalTo(true));
        }
    }

    @Test
    void aQueryItsVectorizerCannotTakeIsRefused() {
        Refused image = assertThrows(Refused.class, () -> vectorizer.embed(definition(mocked("azureOpenAI")), FIELD,
                new Input("imageUrl", base + "/image.png")));
        assertThat(String.valueOf(image.response().getEntity()), containsString("vectorizes text only"));
        VectorField bare = new VectorField("v", "_vec_v", 4, "Edm.Single", "cosine", "bare", true, false);
        Refused none = assertThrows(Refused.class, () -> vectorizer.embed(definition(mocked("azureOpenAI")), bare,
                new Input("text", "hello")));
        assertThat(String.valueOf(none.response().getEntity()), containsString("has no vectorizer"));
        Refused notBase64 = assertThrows(Refused.class, () -> vectorizer.embed(definition(mocked("aml")), FIELD,
                new Input("imageBinary", "%%%")));
        assertThat(notBase64.response().getStatus(), equalTo(400));
    }

    @Test
    void vectorsTakeTheFieldsElementType() {
        assertThat(SearchVectorizer.elements(List.of(0.5, -1.0, 1.0), "Edm.SByte"), contains(64, -127, 127));
        assertThat(SearchVectorizer.elements(List.of(1.0, -0.5), "Edm.Int16"), contains(32767, -16383));
        // Whole numbers an endpoint already scaled are kept, within the type's range.
        assertThat(SearchVectorizer.elements(List.of(100.0, -3.0, 500.0), "Edm.SByte"), contains(100, -3, 127));
        assertThat(SearchVectorizer.elements(List.of(1.0, -1.0, 1.0, 1.0, -1.0, -1.0, -1.0, 0.5, 1.0, -1.0, -1.0,
                -1.0, -1.0, -1.0, -1.0, -1.0), "Edm.Byte"), contains(0b1011_0001, 0b1000_0000));
        assertThat(SearchVectorizer.statusName(404), equalTo("NotFound"));
    }
}
