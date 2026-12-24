package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Mints RS256-signed Entra ID JWTs without a JWT library — JCA {@code Signature("SHA256withRSA")}
 * over the {@code base64url(header).base64url(payload)} signing input, consistent with the
 * project's "no extra deps" stance.
 */
@ApplicationScoped
public class TokenIssuer {

    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final SigningKeyProvider keys;
    private final ObjectMapper mapper = CoreJackson.jsonMapper();

    @Inject
    public TokenIssuer(SigningKeyProvider keys) {
        this.keys = keys;
    }

    /**
     * @param tenantId        directory tenant id ({@code tid})
     * @param issuer          fully-qualified issuer ({@code iss})
     * @param audience        token audience ({@code aud})
     * @param subject         subject ({@code sub}); for app-only tokens this is the SP object id
     * @param oid             directory object id ({@code oid})
     * @param appId           client application id ({@code appid}/{@code azp})
     * @param scope           space-delimited scopes ({@code scp}); null for app-only tokens
     * @param version         "1.0" or "2.0" — controls {@code ver} and appid vs azp
     * @param idtyp           identity type ({@code idtyp}); "app" for app-only tokens, null otherwise
     * @param lifetimeSeconds access token lifetime
     */
    public record TokenSpec(
        String tenantId,
        String issuer,
        String audience,
        String subject,
        String oid,
        String appId,
        String scope,
        String version,
        String idtyp,
        long lifetimeSeconds
    ) {}

    /** Stable GUID derived from an arbitrary seed, for synthetic directory object ids. */
    public static String deterministicGuid(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Returns the compact serialised, signed JWT. */
    public String issue(TokenSpec spec) {
        return issue(spec, Map.of());
    }

    /**
     * The claims that name the signed-in user in an access token, as Entra writes them: {@code upn} and
     * {@code unique_name} in v1.0 tokens, {@code preferred_username} in v2.0 tokens.
     */
    public static Map<String, Object> userClaims(String version, String userPrincipalName) {
        Map<String, Object> claims = new LinkedHashMap<>();
        if (userPrincipalName == null || userPrincipalName.isBlank()) {
            return claims;
        }
        if ("2.0".equals(version)) {
            claims.put("preferred_username", userPrincipalName);
        } else {
            claims.put("upn", userPrincipalName);
            claims.put("unique_name", userPrincipalName);
        }
        return claims;
    }

    /** Adds a {@code roles} claim to {@code claims} when any role was assigned; Entra omits it otherwise. */
    static Map<String, Object> withRoles(Map<String, Object> claims, List<String> roles) {
        if (!roles.isEmpty()) {
            claims.put("roles", List.copyOf(roles));
        }
        return claims;
    }

    /**
     * Mints an ID token: the same claim set as {@link #issue}, plus the OIDC-specific claims
     * {@code nonce}/{@code name}/{@code preferred_username}/{@code email}. {@code nonce} must echo
     * the value from the {@code /authorize} request or MSAL rejects the token as a replay.
     * As in Entra, no {@code azp} or {@code appid} names a calling client: {@link #isAccessToken} tells
     * the two kinds apart by it, since both can carry the same {@code aud}.
     */
    public String issueIdToken(TokenSpec spec, String nonce, String name, String preferredUsername,
                                String email) {
        Map<String, Object> extra = new LinkedHashMap<>();
        putIfPresent(extra, "nonce", nonce);
        putIfPresent(extra, "name", name);
        putIfPresent(extra, "preferred_username", preferredUsername);
        putIfPresent(extra, "email", email);
        return issue(new TokenSpec(spec.tenantId(), spec.issuer(), spec.audience(), spec.subject(), spec.oid(), null,
                spec.scope(), spec.version(), spec.idtyp(), spec.lifetimeSeconds()), extra);
    }

    /** Whether {@code claims}, of a token this emulator signed, are an access token's rather than an ID token's. */
    static boolean isAccessToken(JsonNode claims) {
        return claims.has("azp") || claims.has("appid");
    }

    private static void putIfPresent(Map<String, Object> claims, String key, String value) {
        if (value != null && !value.isBlank()) {
            claims.put(key, value);
        }
    }

    /**
     * Mints a token carrying {@code extraClaims} alongside the standard claim set. ACR's registry
     * tokens use this for the {@code access} claim that clients decode to read their permissions.
     */
    public String issue(TokenSpec spec, Map<String, Object> extraClaims) {
        Instant now = Instant.now();
        long iat = now.getEpochSecond();
        long exp = iat + spec.lifetimeSeconds();

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("typ", "JWT");
        header.put("alg", "RS256");
        header.put("kid", keys.kid());

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", spec.issuer());
        claims.put("sub", spec.subject());
        claims.put("aud", spec.audience());
        claims.put("exp", exp);
        claims.put("iat", iat);
        claims.put("nbf", iat);
        claims.put("oid", spec.oid());
        claims.put("tid", spec.tenantId());
        claims.put("ver", spec.version());
        if (spec.appId() != null) {
            claims.put("2.0".equals(spec.version()) ? "azp" : "appid", spec.appId());
        }
        if (spec.scope() != null && !spec.scope().isBlank()) {
            claims.put("scp", spec.scope());
        }
        if (spec.idtyp() != null && !spec.idtyp().isBlank()) {
            claims.put("idtyp", spec.idtyp());
        }
        claims.putAll(extraClaims);
        claims.put("uti", newUti());

        try {
            String signingInput =
                URL.encodeToString(mapper.writeValueAsBytes(header)) + "." +
                URL.encodeToString(mapper.writeValueAsBytes(claims));

            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(keys.privateKey());
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            String signature = URL.encodeToString(signer.sign());

            return signingInput + "." + signature;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign token", e);
        }
    }

    /** Unique per-token identifier ({@code uti}) — 128 bits of randomness, base64url, like Azure. */
    private static String newUti() {
        byte[] bytes = new byte[16];
        SECURE_RANDOM.nextBytes(bytes);
        return URL.encodeToString(bytes);
    }
}
