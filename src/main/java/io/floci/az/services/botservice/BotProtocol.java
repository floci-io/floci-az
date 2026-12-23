package io.floci.az.services.botservice;

import io.floci.core.json.CoreJackson;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;

final class BotProtocol {
    static final JsonMapper JSON = CoreJackson.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private BotProtocol() {}

    static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.asString() : "";
    }

    static URI webUri(String value) {
        URI uri = URI.create(value);
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null || uri.getRawQuery() != null) {
            throw new IllegalArgumentException("Expected a web URL without credentials, query or fragment");
        }
        return uri;
    }

    static Response error(int status, String code, String message) {
        return new Failure(status, code, message, null, null).response();
    }

    record Failure(int status, String code, String message, String subCode, Integer retryAfter) {
        Response response() {
            ObjectNode body = JSON.createObjectNode();
            ObjectNode error = body.putObject("error").put("code", code).put("message", message);
            if (subCode != null) {
                error.put("subCode", subCode);
            }
            Response.ResponseBuilder response = Response.status(status).entity(body);
            if (retryAfter != null) {
                response.header("Retry-After", retryAfter);
            }
            return response.build();
        }
    }
}
