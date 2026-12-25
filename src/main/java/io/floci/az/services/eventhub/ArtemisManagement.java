package io.floci.az.services.eventhub;

import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.core.json.CoreJackson;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Runs management operations on an Artemis broker over its Jolokia endpoint, many in one request: an event hub is
 * hundreds of broker objects, and Jolokia takes an array of operations and runs them in order.
 */
final class ArtemisManagement {

    /** What the broker answers when it is asked to create an address it has (AMQ229204). */
    static final Pattern ALREADY_EXISTS = Pattern.compile("AMQ229204");
    /** What it answers when it is asked to remove a queue (AMQ229017) or an address (AMQ229203) it does not have. */
    static final Pattern NOT_FOUND = Pattern.compile("AMQ229017|AMQ229203");

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    /** The user the image creates; the broker runs without security, but its web console asks for one. */
    private static final String AUTHORIZATION = "Basic "
            + Base64.getEncoder().encodeToString("artemis:artemis".getBytes(StandardCharsets.UTF_8));
    /** The web console starts after the AMQP acceptors a namespace's start waits for. */
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration READY_INTERVAL = Duration.ofMillis(250);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final int CALLS_PER_REQUEST = 200;

    /**
     * One operation.
     *
     * @param mbean     the MBean it is on
     * @param operation its name and signature
     * @param arguments its arguments, null allowed
     * @param tolerated the errors that leave the broker as the call wants it, or null when there are none
     */
    record Call(String mbean, String operation, List<Object> arguments, Pattern tolerated) {
    }

    private final URI jolokia;

    ArtemisManagement(EndpointInfo console) {
        this(URI.create("http://" + console.host() + ":" + console.port() + "/console/jolokia"));
    }

    ArtemisManagement(URI jolokia) {
        this.jolokia = jolokia;
    }

    /**
     * Runs {@code calls} in order.
     *
     * @throws IllegalStateException for the first call the broker refused with an error it does not tolerate, once the
     *                               request that held it is done, or when the broker did not answer
     */
    void execute(List<Call> calls) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            awaitReady(http);
            for (int from = 0; from < calls.size(); from += CALLS_PER_REQUEST) {
                List<Call> batch = calls.subList(from, Math.min(calls.size(), from + CALLS_PER_REQUEST));
                check(batch, http.send(request().timeout(REQUEST_TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body(batch))).build(),
                        HttpResponse.BodyHandlers.ofString()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the broker was changed", e);
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("The broker's management endpoint failed: " + e.getMessage(), e);
        }
    }

    static String json(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    private static String body(List<Call> calls) {
        ArrayNode requests = MAPPER.createArrayNode();
        for (Call call : calls) {
            ObjectNode request = requests.addObject();
            request.put("type", "exec");
            request.put("mbean", call.mbean());
            request.put("operation", call.operation());
            request.set("arguments", MAPPER.valueToTree(call.arguments()));
        }
        return requests.toString();
    }

    private static void check(List<Call> calls, HttpResponse<String> response) {
        JsonNode answers = response.statusCode() == 200 ? MAPPER.readTree(response.body()) : null;
        if (answers == null || !answers.isArray() || answers.size() != calls.size()) {
            throw new IllegalStateException("The broker's management endpoint answered HTTP " + response.statusCode()
                    + " without a result for every operation");
        }
        for (int i = 0; i < calls.size(); i++) {
            JsonNode answer = answers.get(i);
            String error = answer.path("error").asString("");
            Pattern tolerated = calls.get(i).tolerated();
            if (answer.path("status").asInt(0) != 200 && (tolerated == null || !tolerated.matcher(error).find())) {
                throw new IllegalStateException("The broker refused " + calls.get(i).operation() + " "
                        + calls.get(i).arguments() + ": " + error);
            }
        }
    }

    private void awaitReady(HttpClient http) throws InterruptedException {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (true) {
            String problem;
            try {
                int status = http.send(request().timeout(Duration.ofSeconds(3)).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status == 200) {
                    return;
                }
                problem = "HTTP " + status;
            } catch (IOException e) {
                problem = e.toString();
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("The broker's management endpoint did not answer within "
                        + READY_TIMEOUT.toSeconds() + " s: " + problem);
            }
            Thread.sleep(READY_INTERVAL);
        }
    }

    private HttpRequest.Builder request() {
        return HttpRequest.newBuilder(jolokia).header("Authorization", AUTHORIZATION);
    }
}
