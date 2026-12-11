package io.floci.az.services.search;

import io.floci.az.core.JacksonConfig;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The answers of the Azure AI Search data plane: JSON with the OData content type, and errors in the
 * {@code {"error":{"code","message"}}} envelope the data-plane spec declares. The spec names no error codes; the
 * codes, {@code details} and messages here follow a recording of a real service (api-version {@code 2025-09-01}).
 * Azure answers some errors with an empty {@code code}: those a request fails to parse as, and a missing index.
 */
final class SearchErrors {

    /** The content type the service answers with, as Azure sends it. */
    static final String JSON = "application/json; odata.metadata=minimal; odata.streaming=true; charset=utf-8";

    /** The code Azure answers a request it cannot read with, and a precondition or a lookup that fails. */
    static final String NO_CODE = "";
    static final String OPERATION_NOT_ALLOWED = "OperationNotAllowed";

    /** Azure's prefix of a refused request's message. */
    static final String INVALID_PREFIX = "The request is invalid. Details: ";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private SearchErrors() {
    }

    /** {@code status} with {@code body} as JSON. */
    static Response.ResponseBuilder json(int status, Map<String, Object> body) {
        return Response.status(status).type(JSON).entity(write(body));
    }

    static Response error(int status, String code, String message) {
        return json(status, envelope(code, message, null)).build();
    }

    /**
     * An error with one entry in {@code details}, as Azure answers a refusal it has a code of its own for: the
     * detail repeats the message, or a shorter form of it.
     */
    static Response error(int status, String code, String message, String detailCode, String detailMessage) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", detailCode);
        detail.put("message", detailMessage);
        return json(status, envelope(code, message, List.of(detail))).build();
    }

    /** A request whose JSON does not fit the model: Azure answers these with no code. */
    static Response invalid(String detail) {
        return error(400, NO_CODE, INVALID_PREFIX + detail);
    }

    /**
     * A JSON value of the wrong type, in the words of Azure's OData reader: {@code Cannot convert the literal '3'
     * to the expected type 'Edm.String'.}
     */
    static Response cannotConvert(Object literal, String edmType) {
        return invalid(cannotConvertDetail(literal, edmType));
    }

    /** A request that reads well but that the service refuses to carry out. */
    static Response notAllowed(String detail) {
        return error(400, OPERATION_NOT_ALLOWED, INVALID_PREFIX + detail);
    }

    private static String cannotConvertDetail(Object literal, String edmType) {
        return "Cannot convert the literal '" + literal + "' to the expected type '" + edmType + "'.";
    }

    static Response notFound(String message) {
        return error(404, "ResourceNotFound", message);
    }

    /** A request on an index that does not exist: Azure answers it with no code. */
    static Response indexNotFound(String service, String index) {
        return error(404, NO_CODE, indexNotFoundMessage(service, index));
    }

    private static String indexNotFoundMessage(String service, String index) {
        return "No index with the name '" + index + "' was found in the service '" + service + "'.";
    }

    static Response preconditionFailed() {
        return error(412, NO_CODE, "The precondition given in one of the request headers evaluated to false. No"
                + " change was made to the resource from this request.");
    }

    /** {@code 403} for an {@code api-key} that is not one of the service's keys. */
    static Response forbidden() {
        return error(403, NO_CODE, "The given API key doesn't match service's internal, primary or secondary keys.");
    }

    /** {@code 401} with a Bearer challenge and no body, as Azure answers a request with no usable credential. */
    static Response unauthorized(String challenge) {
        return Response.status(401).header("WWW-Authenticate", challenge).build();
    }

    static Response methodNotAllowed() {
        return error(405, "MethodNotAllowed", "The HTTP method is not allowed on this resource.");
    }

    // ── Refusals ─────────────────────────────────────────────────────────────

    /**
     * A refused request, thrown while a request is read or carried out. It carries the answer, and as its message
     * the answer's {@code error.message}, for what reports the refusal elsewhere: an indexer's run, a skill.
     */
    static final class Refused extends RuntimeException {
        private final transient Response response;

        private Refused(Response response, String message) {
            super(message, null, false, false);
            this.response = response;
        }

        /**
         * A refusal with an answer built elsewhere, which is not a data-plane error: an ARM error, or a success that
         * ends a store change early. Its message is the answer's status, such as {@code 204 No Content}, so
         * {@link #getMessage()} is never null.
         */
        static Refused answering(Response response) {
            Response.StatusType status = response.getStatusInfo();
            return new Refused(response, status.getStatusCode() + " " + status.getReasonPhrase());
        }

        /** {@link SearchErrors#error(int, String, String)} as a refusal. */
        static Refused error(int status, String code, String message) {
            return new Refused(SearchErrors.error(status, code, message), message);
        }

        /** {@link SearchErrors#error(int, String, String, String, String)} as a refusal. */
        static Refused error(int status, String code, String message, String detailCode, String detailMessage) {
            return new Refused(SearchErrors.error(status, code, message, detailCode, detailMessage), message);
        }

        /** {@link SearchErrors#invalid} as a refusal. */
        static Refused invalid(String detail) {
            return error(400, NO_CODE, INVALID_PREFIX + detail);
        }

        /** {@link SearchErrors#cannotConvert} as a refusal. */
        static Refused cannotConvert(Object literal, String edmType) {
            return invalid(cannotConvertDetail(literal, edmType));
        }

        /** {@link SearchErrors#notAllowed} as a refusal. */
        static Refused notAllowed(String detail) {
            return error(400, OPERATION_NOT_ALLOWED, INVALID_PREFIX + detail);
        }

        /** {@link SearchErrors#indexNotFound} as a refusal. */
        static Refused indexNotFound(String service, String index) {
            return error(404, NO_CODE, indexNotFoundMessage(service, index));
        }

        Response response() {
            return response;
        }
    }

    private static Map<String, Object> envelope(String code, String message, List<Map<String, Object>> details) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (details != null) {
            error.put("details", details);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return body;
    }

    private static String write(Map<String, Object> body) {
        try {
            return MAPPER.writeValueAsString(body);
        } catch (JacksonException e) {
            throw new IllegalStateException("A search response could not be written as JSON", e);
        }
    }
}
