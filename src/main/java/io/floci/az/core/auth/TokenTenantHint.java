package io.floci.az.core.auth;

import io.floci.az.core.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.Optional;

/**
 * The {@code tid} claim of a Bearer token, read as a hint of the caller's tenant. The token is decoded, never
 * verified: nothing here authenticates anyone, so the hint only decides which tenant's view a request gets, the
 * way a client that already holds a token for that tenant would see it. Verifying the signature, issuer and
 * audience is strict auth's job.
 *
 * <p>Anything that is not a three-part JWT with a JSON payload carrying a textual {@code tid} gives no hint.
 */
public final class TokenTenantHint {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String BEARER = "Bearer ";

    private TokenTenantHint() {
    }

    /** The {@code tid} of the Bearer token in an {@code Authorization} header value, if it carries one. */
    public static Optional<String> of(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return Optional.empty();
        }
        String[] parts = authorization.substring(BEARER.length()).trim().split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            JsonNode tid = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1])).path("tid");
            return tid.isString() && !tid.asString().isBlank() ? Optional.of(tid.asString()) : Optional.empty();
        } catch (IllegalArgumentException | JacksonException ignored) {
            // Not base64url or not JSON: an opaque token, which simply gives no hint.
            return Optional.empty();
        }
    }
}
