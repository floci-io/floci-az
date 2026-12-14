package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The Graph response envelopes the application, group and user endpoints share: JSON bodies and the {@code error} object. */
final class GraphResponses {

    private final ObjectMapper mapper;

    GraphResponses(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    Response json(int status, Object body) {
        return Response.status(status).entity(write(body)).type(MediaType.APPLICATION_JSON).build();
    }

    Response noContent() {
        return Response.noContent().build();
    }

    Response badRequest(String message) {
        return error(400, "Request_BadRequest", message);
    }

    Response notFound(String id) {
        return error(404, "Request_ResourceNotFound",
                "Resource '" + id + "' does not exist or one of its queried reference-property objects are not present.");
    }

    Response methodNotAllowed() {
        return Response.status(405).build();
    }

    Response error(int status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("innerError", Map.of("date", Instant.now().toString(), "request-id", UUID.randomUUID().toString(),
                "client-request-id", UUID.randomUUID().toString()));
        return json(status, Map.of("error", error));
    }

    /** The request's JSON object; an empty map for no body, null when the body is not a JSON object. */
    Map<String, Object> readObject(AzureRequest request) {
        try {
            byte[] bytes = request.bodyStream() == null ? new byte[0] : request.bodyStream().readAllBytes();
            if (bytes.length == 0) {
                return Map.of();
            }
            Object parsed = mapper.readValue(bytes, Object.class);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        } catch (JacksonException | IOException e) {
            return null;
        }
    }

    private String write(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
