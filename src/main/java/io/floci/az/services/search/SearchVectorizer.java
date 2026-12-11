package io.floci.az.services.search;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.JacksonConfig;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchSolrSchema.VectorField;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Turns the text or image of a vector query ({@code kind} {@code text}, {@code imageUrl} or {@code imageBinary}) into
 * the vector it searches with, through the vectorizer of the searched field's profile, as Azure does at query time.
 *
 * <ul>
 *   <li>{@code customWebApi} is called at its own URI with the custom Web API payload Learn documents
 *       ({@code {"values": [{"recordId": "0", "data": {"text": ...}}]}}, answering {@code data.vector}).</li>
 *   <li>{@code openAICompatible} (a newer api-version's kind) is called at its own URI as an OpenAI embeddings
 *       endpoint.</li>
 *   <li>{@code azureOpenAI} takes text only. In {@code proxy} mode the text goes to the configured
 *       OpenAI-compatible endpoint; otherwise, as {@code aiServicesVision} and {@code aml} always, the vector comes
 *       from the mock: a deterministic one computed from the words of the text, or from the bytes of the image, so
 *       the same input always finds the same neighbours.</li>
 * </ul>
 *
 * <p>An endpoint that answers an error is Azure's recorded {@code 502}: "Could not complete vectorization action. The
 * vectorization endpoint returned status code '401' (Unauthorized)."
 */
@ApplicationScoped
public class SearchVectorizer {

    private static final Logger LOG = Logger.getLogger(SearchVectorizer.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    static final String TEXT = "text";
    static final String IMAGE_URL = "imageUrl";
    static final String IMAGE_BINARY = "imageBinary";
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    /** The largest image a query may name: Azure's limit is not documented, so a generous one. */
    static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    /** The largest answer an embedding endpoint may give: far more than a 4096-dimension vector needs. */
    static final int MAX_ANSWER_BYTES = 16 * 1024 * 1024;
    /** The most redirects an image URL is followed through. */
    private static final int MAX_REDIRECTS = 5;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /** The longest timeout a vectorizer may set: Learn's limit for a custom Web API call, 230 seconds. */
    static final Duration MAX_TIMEOUT = Duration.ofSeconds(230);

    /**
     * What a vector query asks to be embedded.
     *
     * @param kind  {@code text}, {@code imageUrl} or {@code imageBinary}
     * @param value the text, the image's URL, or its bytes in base 64
     */
    record Input(String kind, String value) {
    }

    private final EmulatorConfig config;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    /** For image URLs: redirects are followed by {@link #imageBytes}, which checks where each one leads. */
    private final HttpClient images = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Inject
    public SearchVectorizer(EmulatorConfig config) {
        this.config = config;
    }

    /**
     * The vector of {@code input} for {@code field}, in the field's element type: floats, whole numbers for
     * {@code Edm.Int16} and {@code Edm.SByte}, packed bits for {@code Edm.Byte}.
     */
    List<Number> embed(Map<String, Object> definition, VectorField field, Input input) {
        Map<String, Object> profile = SearchSolrSchema.vectorSection(definition, "profiles", field.profile());
        if (!(profile.get("vectorizer") instanceof String name)) {
            throw SearchVectors.invalid("The field '" + field.path() + "' has no vectorizer in its vector search"
                    + " profile '" + field.profile() + "', so a vector query of kind '" + input.kind() + "' cannot"
                    + " search it.");
        }
        Map<String, Object> vectorizer = SearchSolrSchema.vectorSection(definition, "vectorizers", name);
        String kind = String.valueOf(vectorizer.get("kind"));
        boolean image = !TEXT.equals(input.kind());
        if (image && "azureOpenAI".equals(kind)) {
            throw SearchVectors.invalid("The vectorizer '" + name + "' of field '" + field.path() + "' is of kind"
                    + " 'azureOpenAI', which vectorizes text only, not a vector query of kind '" + input.kind()
                    + "'.");
        }
        List<Double> vector = switch (kind) {
            case "customWebApi" -> customWebApi(parameters(vectorizer, "customWebApiParameters"), input);
            case "openAICompatible" -> {
                requireText(input, name, kind, field);
                Map<String, Object> parameters = parameters(vectorizer, "openAICompatibleParameters");
                yield openAi(String.valueOf(parameters.get("uri")), headers(parameters.get("headers")),
                        string(parameters.get("modelName")), input.value(), null, timeout());
            }
            case "azureOpenAI" -> proxied()
                    ? proxy(parameters(vectorizer, "azureOpenAIParameters"), input.value(), null)
                    : mock(input, field.dimensions());
            default -> mock(input, field.dimensions());
        };
        // One value per dimension; packed bits are packed below.
        if (vector.size() != field.dimensions()) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "The vectorizer '" + name + "' answered"
                    + " a vector of " + vector.size() + " dimensions for the field '" + field.path() + "', which has "
                    + field.dimensions() + "."));
        }
        return elements(vector, field.element());
    }

    /**
     * The embedding of {@code text} for an {@code AzureOpenAIEmbeddingSkill}: from the configured endpoint in
     * {@code proxy} mode, else from the mock, as an {@code azureOpenAI} vectorizer embeds a query.
     *
     * @param skill the skill, whose {@code deploymentId} and {@code modelName} name the model
     * @throws Refused when the endpoint fails
     */
    List<Double> embedForSkill(Map<String, Object> skill, String text, int dimensions) {
        // A skill's own dimensions go to the endpoint, as the text-embedding-3 models take them.
        Integer asked = skill.get("dimensions") instanceof Number number ? number.intValue() : null;
        List<Double> vector = proxied() ? proxy(skill, text, asked) : mock(new Input(TEXT, text), dimensions);
        if (vector.size() != dimensions) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "The embedding endpoint answered a"
                    + " vector of " + vector.size() + " dimensions, not " + dimensions + "."));
        }
        return vector;
    }

    /**
     * A custom Web API skill's call, as Learn describes it: {@code {"values": [{"recordId", "data"}]}} out, the same
     * shape back, through the same bounded client as the vectorizers.
     *
     * @throws Refused when the endpoint cannot be reached or answers an error
     */
    JsonNode webApiSkill(String uri, String method, Map<String, String> headers, Map<String, Object> body,
                         Duration timeout) {
        return call(uri, method, headers, body, timeout);
    }

    private boolean proxied() {
        return "proxy".equalsIgnoreCase(config.services().search().vectorizer().mode());
    }

    private Duration timeout() {
        return bounded(Duration.ofSeconds(config.services().search().vectorizer().timeoutSeconds()));
    }

    /** A timeout between one second and {@link #MAX_TIMEOUT}. */
    static Duration bounded(Duration timeout) {
        if (timeout.compareTo(Duration.ofSeconds(1)) < 0) {
            return Duration.ofSeconds(1);
        }
        return timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout;
    }

    /** A parameter that should be a string, or null when it is not one. */
    private static String string(Object value) {
        return value instanceof String text ? text : null;
    }

    private static void requireText(Input input, String name, String kind, VectorField field) {
        if (!TEXT.equals(input.kind())) {
            throw SearchVectors.invalid("The vectorizer '" + name + "' of field '" + field.path() + "' is of kind '"
                    + kind + "', which vectorizes text only, not a vector query of kind '" + input.kind() + "'.");
        }
    }

    // ── The mock ─────────────────────────────────────────────────────────────

    /**
     * A deterministic unit vector of {@code dimensions}: for text, the sum of one pseudo-random direction per word
     * (lower-cased), so texts that share words lie close; for an image, one direction from its bytes.
     */
    List<Double> mock(Input input, int dimensions) {
        double[] sum = new double[dimensions];
        if (TEXT.equals(input.kind())) {
            Map<String, Integer> words = new LinkedHashMap<>();
            WORD.matcher(input.value().toLowerCase(Locale.ROOT)).results()
                    .forEach(match -> words.merge(match.group(), 1, Integer::sum));
            if (words.isEmpty()) {
                words.put(input.value(), 1);
            }
            // One direction per distinct word, counted as often as the word occurs.
            words.forEach((word, times) -> add(sum, direction(word.getBytes(StandardCharsets.UTF_8), dimensions),
                    times));
        } else {
            add(sum, direction(imageBytes(input), dimensions), 1);
        }
        return unit(sum);
    }

    /** The image a query names: its bytes from base 64, or downloaded from its URL as Azure downloads it. */
    private byte[] imageBytes(Input input) {
        if (IMAGE_BINARY.equals(input.kind())) {
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(input.value());
            } catch (IllegalArgumentException e) {
                throw SearchVectors.invalid("The 'base64Image' of a vector query is not valid base 64.");
            }
            if (bytes.length > MAX_IMAGE_BYTES) {
                throw SearchVectors.invalid("The 'base64Image' of a vector query is larger than " + MAX_IMAGE_BYTES
                        + " bytes.");
            }
            return bytes;
        }
        URI uri;
        try {
            uri = URI.create(input.value());
        } catch (IllegalArgumentException e) {
            throw SearchVectors.invalid("The 'url' of a vector query is not a valid URL: '" + input.value() + "'.");
        }
        long deadline = System.nanoTime() + timeout().toNanos();
        try {
            // Redirects are followed here, not by the client, so each address they lead to is checked too.
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                HttpRequest request = imageRequest(uri, input.value());
                Duration left = Duration.ofNanos(deadline - System.nanoTime());
                if (left.isNegative() || left.isZero()) {
                    throw new TimeoutException();
                }
                Fetched fetched = fetch(images, request, MAX_IMAGE_BYTES, left);
                if (fetched.status() / 100 == 3 && fetched.location() != null) {
                    try {
                        uri = uri.resolve(fetched.location());
                    } catch (IllegalArgumentException e) {
                        break;
                    }
                    continue;
                }
                if (fetched.status() / 100 != 2) {
                    throw SearchVectors.invalid("Could not download the image at '" + input.value()
                            + "': it answered status code '" + fetched.status() + "'.");
                }
                return fetched.body();
            }
            throw SearchVectors.invalid("Could not download the image at '" + input.value() + "': it redirected"
                    + " more than " + MAX_REDIRECTS + " times, or to no valid URL.");
        } catch (IOException e) {
            throw SearchVectors.invalid("Could not download the image at '" + input.value() + "': it could not be"
                    + " reached, was cut off, or is larger than " + MAX_IMAGE_BYTES + " bytes.");
        } catch (TimeoutException e) {
            throw SearchVectors.invalid("Could not download the image at '" + input.value() + "': it did not"
                    + " arrive within " + timeout().toSeconds() + " seconds.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw SearchVectors.invalid("Could not download the image at '" + input.value() + "'.");
        }
    }

    /**
     * A request for an image at {@code uri}, checked first: an http or https URL whose host, unless
     * {@code allow-private-image-urls} is set, resolves to public addresses only, as Azure, which fetches from the
     * internet, can reach no private network.
     */
    private HttpRequest imageRequest(URI uri, String sent) {
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null) {
            throw SearchVectors.invalid("The 'url' of a vector query must be an http or https URL: '" + sent + "'.");
        }
        if (!config.services().search().vectorizer().allowPrivateImageUrls()) {
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(uri.getHost());
            } catch (UnknownHostException e) {
                throw SearchVectors.invalid("Could not download the image at '" + sent + "': its host '"
                        + uri.getHost() + "' is not known.");
            }
            for (InetAddress address : addresses) {
                if (!publicAddress(address)) {
                    throw SearchVectors.invalid("Could not download the image at '" + sent + "': '" + uri.getHost()
                            + "' is a loopback, private or link-local address, which Azure cannot reach. Set"
                            + " floci-az.services.search.vectorizer.allow-private-image-urls to fetch from it.");
                }
            }
        }
        try {
            return HttpRequest.newBuilder(uri).timeout(timeout()).GET().build();
        } catch (IllegalArgumentException e) {
            throw SearchVectors.invalid("The 'url' of a vector query is not a valid URL: '" + sent + "'.");
        }
    }

    /**
     * Whether an address is on the public internet: not loopback, unspecified, link-local (cloud metadata),
     * site-local, unique-local (fc00::/7), shared (100.64.0.0/10) or multicast.
     */
    static boolean publicAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc) {
            return false;
        }
        return bytes.length != 4 || (bytes[0] & 0xff) != 100 || (bytes[1] & 0xc0) != 64;
    }

    /** A response's status, its body when the status is a success, and where a redirect points. */
    private record Fetched(int status, byte[] body, String location) {
    }

    /**
     * Sends a request and reads the answer within {@code deadline}, headers and body together, and no more than
     * {@code limit} bytes of it; an error status's body is not read. A request past its deadline is cancelled.
     *
     * @throws IOException      the request failed, or the body was cut off or larger than {@code limit}
     * @throws TimeoutException the answer did not arrive in full within {@code deadline}
     */
    private Fetched fetch(HttpClient client, HttpRequest request, int limit, Duration deadline)
            throws IOException, TimeoutException, InterruptedException {
        HttpResponse.BodyHandler<byte[]> handler = info -> info.statusCode() / 100 != 2
                ? HttpResponse.BodySubscribers.replacing(new byte[0])
                : HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), limit).apply(info);
        CompletableFuture<HttpResponse<byte[]>> future = client.sendAsync(request, handler);
        try {
            HttpResponse<byte[]> response = future.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
            return new Fetched(response.statusCode(), response.body(),
                    response.headers().firstValue("Location").orElse(null));
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException failed ? failed : new IOException(e.getCause());
        } catch (TimeoutException | InterruptedException e) {
            future.cancel(true);
            throw e;
        }
    }

    /** A pseudo-random direction seeded by the SHA-256 of {@code seed}: the same bytes, the same direction. */
    private static double[] direction(byte[] seed, int dimensions) {
        Random random = new Random(ByteBuffer.wrap(sha256(seed)).getLong());
        double[] direction = new double[dimensions];
        for (int i = 0; i < dimensions; i++) {
            direction[i] = random.nextGaussian();
        }
        return direction;
    }

    private static void add(double[] sum, double[] more, int times) {
        for (int i = 0; i < sum.length; i++) {
            sum[i] += more[i] * times;
        }
    }

    private static List<Double> unit(double[] vector) {
        double norm = 0;
        for (double value : vector) {
            norm += value * value;
        }
        double length = Math.sqrt(norm);
        List<Double> unit = new ArrayList<>(vector.length);
        for (double value : vector) {
            unit.add(length == 0 ? 0.0 : value / length);
        }
        return unit;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * A vector in a field's element type: floats as they are; whole numbers scaled from -1..1 to the type's range,
     * or, when the vector already holds larger values, rounded and kept in range; and for packed bits, one bit per
     * dimension (set where the value is positive), eight to a byte.
     */
    static List<Number> elements(List<Double> vector, String element) {
        List<Number> converted = new ArrayList<>(vector.size());
        // An endpoint may answer whole numbers already in the field's range: kept as they are, not scaled again.
        boolean scaled = vector.stream().anyMatch(value -> Math.abs(value) > 1);
        switch (element) {
            case "Edm.SByte" -> vector.forEach(value -> converted.add(whole(value, scaled, 127, -128)));
            case "Edm.Int16" -> vector.forEach(value -> converted.add(whole(value, scaled, 32767, -32768)));
            case "Edm.Byte" -> {
                for (int i = 0; i < vector.size(); i += Byte.SIZE) {
                    int packed = 0;
                    for (int bit = 0; bit < Byte.SIZE && i + bit < vector.size(); bit++) {
                        packed = packed << 1 | (vector.get(i + bit) > 0 ? 1 : 0);
                    }
                    converted.add(packed);
                }
            }
            default -> {
                double limit = SearchVectors.largest(element);
                if (vector.stream().anyMatch(value -> Math.abs(value) > limit)) {
                    throw unreachable("its vector holds a value " + element + " cannot hold");
                }
                converted.addAll(vector);
            }
        }
        return converted;
    }

    private static double clamp(double value) {
        return Math.max(-1, Math.min(1, value));
    }

    /** A whole number of a field's range: scaled from -1..1, or rounded and kept in range when already scaled. */
    private static int whole(double value, boolean scaled, int max, int min) {
        if (scaled) {
            return (int) Math.max(min, Math.min(max, Math.round(value)));
        }
        return (int) Math.round(clamp(value) * max);
    }

    // ── Endpoints ────────────────────────────────────────────────────────────

    /** Text to the configured OpenAI-compatible endpoint, for the model the configuration or vectorizer names. */
    private List<Double> proxy(Map<String, Object> parameters, String text, Integer dimensions) {
        EmulatorConfig.SearchVectorizerConfig settings = config.services().search().vectorizer();
        String base = settings.proxyUrl().orElseThrow(() -> new Refused(SearchErrors.error(502, SearchErrors.NO_CODE,
                "Could not complete vectorization action. floci-az's vectorizer proxy has no proxy-url.")));
        Map<String, String> headers = new LinkedHashMap<>();
        settings.proxyApiKey().ifPresent(key -> headers.put("Authorization", "Bearer " + key));
        String model = settings.proxyModel().orElse(parameters.get("modelName") instanceof String named ? named
                : string(parameters.get("deploymentId")));
        return openAi(base.replaceAll("/+$", "") + "/embeddings", headers, model, text, dimensions, timeout());
    }

    /**
     * An OpenAI embeddings call: {@code {"input", "model", "dimensions"}} in, {@code data[0].embedding} out.
     * {@code dimensions} is sent only when given.
     */
    private List<Double> openAi(String uri, Map<String, String> headers, String model, String text,
                                Integer dimensions, Duration timeout) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", text);
        if (model != null) {
            body.put("model", model);
        }
        if (dimensions != null) {
            body.put("dimensions", dimensions);
        }
        JsonNode answer = call(uri, "POST", headers, body, timeout);
        return numbers(answer.path("data").path(0).path("embedding"));
    }

    /** The custom Web API vectorizer: one record out, its {@code data.vector} back. */
    private List<Double> customWebApi(Map<String, Object> parameters, Input input) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (IMAGE_BINARY.equals(input.kind())) {
            data.put(IMAGE_BINARY, Map.of("data", input.value()));
        } else {
            data.put(input.kind(), input.value());
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("recordId", "0");
        record.put("data", data);
        String method = parameters.get("httpMethod") instanceof String named ? named.toUpperCase(Locale.ROOT)
                : "POST";
        JsonNode answer = call(String.valueOf(parameters.get("uri")), method, headers(parameters.get("httpHeaders")),
                Map.of("values", List.of(record)), duration(parameters.get("timeout")));
        return numbers(answer.path("values").path(0).path("data").path("vector"));
    }

    private JsonNode call(String uri, String method, Map<String, String> headers, Map<String, Object> body,
                          Duration timeout) {
        HttpRequest.Builder request;
        try {
            URI target = URI.create(uri);
            if (target.getHost() == null) {
                throw unreachable("its URI '" + SearchVectorizerSecrets.redactedUri(uri) + "' is not valid");
            }
            request = HttpRequest.newBuilder(target).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        } catch (IllegalArgumentException | JacksonException e) {
            throw unreachable("its URI '" + SearchVectorizerSecrets.redactedUri(uri) + "' is not valid");
        }
        try {
            headers.forEach(request::header);
        } catch (IllegalArgumentException e) {
            throw unreachable("its headers cannot be sent (" + e.getMessage() + ")");
        }
        try {
            Fetched fetched = fetch(http, request.build(), MAX_ANSWER_BYTES, timeout);
            if (fetched.status() / 100 != 2) {
                throw new Refused(SearchErrors.error(502, SearchErrors.NO_CODE, "Could not complete vectorization"
                        + " action. The vectorization endpoint returned status code '" + fetched.status()
                        + "' (" + statusName(fetched.status()) + ")."));
            }
            return MAPPER.readTree(fetched.body());
        } catch (IOException | JacksonException e) {
            // The URI's sensitive query values are left out, as an index read leaves them out.
            LOG.debugv("Search: vectorization endpoint {0} failed: {1}", SearchVectorizerSecrets.redactedUri(uri),
                    e.getMessage());
            throw unreachable("it could not be reached, did not answer JSON, or answered more than "
                    + MAX_ANSWER_BYTES + " bytes");
        } catch (TimeoutException e) {
            throw unreachable("it did not answer within " + timeout.toSeconds() + " seconds");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unreachable("the call was interrupted");
        }
    }

    private static Refused unreachable(String why) {
        return new Refused(SearchErrors.error(502, SearchErrors.NO_CODE, "Could not complete vectorization action."
                + " The vectorization endpoint failed: " + why + "."));
    }

    /** The name .NET gives an HTTP status, as Azure's message shows it: {@code Unauthorized}, {@code NotFound}. */
    static String statusName(int status) {
        Response.Status known = Response.Status.fromStatusCode(status);
        return known == null ? Integer.toString(status) : known.getReasonPhrase().replace(" ", "").replace("-", "");
    }

    private static List<Double> numbers(JsonNode array) {
        List<Double> numbers = new ArrayList<>();
        if (!array.isArray()) {
            throw unreachable("its answer holds no vector");
        }
        for (JsonNode number : array) {
            if (!number.isNumber() || !Double.isFinite(number.asDouble())) {
                throw unreachable("its answer holds no vector");
            }
            numbers.add(number.asDouble());
        }
        return numbers;
    }

    private static Map<String, Object> parameters(Map<String, Object> vectorizer, String property) {
        return vectorizer.get(property) instanceof Map<?, ?> map ? SearchVectors.cast(map) : Map.of();
    }

    private static Map<String, String> headers(Object sent) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (sent instanceof Map<?, ?> map) {
            map.forEach((name, value) -> {
                if (name != null && value != null) {
                    headers.put(String.valueOf(name), String.valueOf(value));
                }
            });
        }
        return headers;
    }

    /**
     * An XSD {@code dayTimeDuration} such as {@code PT30S}, kept between one second and {@link #MAX_TIMEOUT}; 30
     * seconds when unset or unreadable.
     */
    static Duration duration(Object sent) {
        if (sent instanceof String text) {
            try {
                return bounded(Duration.parse(text));
            } catch (DateTimeParseException e) {
                LOG.debugv("Search: vectorizer timeout {0} is not a duration; using 30 seconds", text);
            }
        }
        return DEFAULT_TIMEOUT;
    }
}
