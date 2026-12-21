package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Renders the token service's JSON bodies: documents, token responses and {@link AadstsError}s. */
@ApplicationScoped
public class EntraResponses {

    private static final Logger LOG = Logger.getLogger(EntraResponses.class);

    private static final DateTimeFormatter AAD_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final IssuerFactory issuers;
    private final ObjectMapper mapper = CoreJackson.jsonMapper();

    @Inject
    public EntraResponses(IssuerFactory issuers) {
        this.issuers = issuers;
    }

    public Response json(Object body) {
        try {
            return Response.ok(mapper.writeValueAsString(body)).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            LOG.errorv(e, "Entra: could not serialise a response body");
            return error(AadstsError.SERIALISATION_FAILED);
        }
    }

    /** A token response; {@code scope} and {@code idToken} are included only when present. */
    public Response token(String accessToken, String idToken, long expiresIn, String scope) {
        return token(accessToken, idToken, expiresIn, scope, null);
    }

    /** A token response that also carries {@code client_info} when it is not null. */
    public Response token(String accessToken, String idToken, long expiresIn, String scope, String clientInfo) {
        return token(accessToken, idToken, expiresIn, scope, clientInfo, null);
    }

    public Response token(String accessToken, String idToken, long expiresIn, String scope, String clientInfo,
                          String refreshToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token_type", "Bearer");
        body.put("expires_in", expiresIn);
        body.put("ext_expires_in", expiresIn);
        if (scope != null && !scope.isBlank()) {
            body.put("scope", scope);
        }
        body.put("access_token", accessToken);
        if (refreshToken != null) {
            body.put("refresh_token", refreshToken);
        }
        if (idToken != null) {
            body.put("id_token", idToken);
        }
        if (clientInfo != null) {
            body.put("client_info", clientInfo);
        }
        return json(body);
    }

    /**
     * A v1 token endpoint response ({@code /{tenant}/oauth2/token}). Live Entra answers there with
     * {@code expires_in}, {@code ext_expires_in}, {@code expires_on} and {@code not_before} as JSON strings, the
     * last two in epoch seconds, and echoes the token's audience as {@code resource}; Learn's v1 code and client
     * credentials pages show the same. {@code expires_on} and {@code not_before} are the access token's own
     * {@code exp} and {@code nbf}, so a client that caches on them agrees with the token. A sign-in token, for no
     * resource, has no {@code resource} and no {@code not_before}, as live Entra's opaque one had neither.
     */
    public Response v1Token(V1Token token) {
        JsonNode claims = accessTokenClaims(token.accessToken());
        long notBefore = claims.path("nbf").asLong();
        long expiresOn = claims.path("exp").asLong();
        String expiresIn = Long.toString(expiresOn - notBefore);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token_type", "Bearer");
        if (token.scope() != null && !token.scope().isBlank()) {
            body.put("scope", token.scope());
        }
        body.put("expires_in", expiresIn);
        body.put("ext_expires_in", expiresIn);
        body.put("expires_on", Long.toString(expiresOn));
        if (token.resource() != null) {
            body.put("not_before", Long.toString(notBefore));
            body.put("resource", token.resource());
        }
        body.put("access_token", token.accessToken());
        if (token.refreshToken() != null) {
            body.put("refresh_token", token.refreshToken());
        }
        if (token.idToken() != null) {
            body.put("id_token", token.idToken());
        }
        if (token.clientInfo() != null) {
            body.put("client_info", token.clientInfo());
        }
        return json(body);
    }

    /** What a v1 token response carries; only {@code accessToken} is required. */
    public record V1Token(String accessToken, String resource, String scope, String idToken, String refreshToken,
                          String clientInfo) {
    }

    private JsonNode accessTokenClaims(String accessToken) {
        String[] parts = accessToken.split("\\.");
        if (parts.length < 2) {
            throw new IllegalStateException("access token is not a JWT");
        }
        try {
            return mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (JacksonException e) {
            throw new IllegalStateException("access token claims could not be read", e);
        }
    }

    /**
     * {@code client_info}: base64url JSON naming the user ({@code uid}) and its home tenant ({@code utid}),
     * returned when the token request sends {@code client_info=1}. MSAL keys its account on it, and MSAL4J
     * builds no account at all from a response that lacks it.
     */
    public String clientInfo(String userObjectId, String tenantId) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("uid", userObjectId);
        info.put("utid", tenantId);
        try {
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mapper.writeValueAsBytes(info));
        } catch (JacksonException e) {
            throw new IllegalStateException("client_info could not be serialised", e);
        }
    }

    /**
     * The Entra error envelope. Azure embeds the {@code AADSTS} code plus trace, correlation and
     * timestamp inside {@code error_description} and repeats them as discrete fields; MSAL and
     * azure-identity read {@code error_codes} for their retry decisions.
     */
    public Response error(AadstsError error, Object... args) {
        String traceId = UUID.randomUUID().toString();
        String correlationId = UUID.randomUUID().toString();
        String timestamp = AAD_TIMESTAMP.format(Instant.now());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error.oauthError());
        body.put("error_description", "AADSTS" + error.code() + ": " + error.message(args)
                + "\r\nTrace ID: " + traceId
                + "\r\nCorrelation ID: " + correlationId
                + "\r\nTimestamp: " + timestamp);
        body.put("error_codes", List.of(error.code()));
        body.put("timestamp", timestamp);
        body.put("trace_id", traceId);
        body.put("correlation_id", correlationId);
        body.put("error_uri", issuers.errorUri(error.code()));
        if (error.suberror() != null) {
            body.put("suberror", error.suberror());
        }
        try {
            return Response.status(error.httpStatus()).entity(mapper.writeValueAsString(body))
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            LOG.errorv(e, "Entra: could not serialise the {0} error body", error);
            return Response.status(error.httpStatus()).build();
        }
    }
}
