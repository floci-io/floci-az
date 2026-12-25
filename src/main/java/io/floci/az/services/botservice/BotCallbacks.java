package io.floci.az.services.botservice;

import io.floci.az.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.math.BigInteger;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.az.services.botservice.BotProtocol.JSON;
import static io.floci.az.services.botservice.BotProtocol.text;

@ApplicationScoped
class BotCallbacks {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "[::1]");
    private final Set<URI> destinations;
    private final HttpClient client;
    private final KeyPair keys;
    private final String kid;

    enum Authentication {
        VALID, MISSING, INVALID_SIGNATURE, WRONG_AUDIENCE, EXPIRED, WRONG_SERVICE_URL
    }

    record Outcome(int status, String result) {}

    @Inject
    BotCallbacks(EmulatorConfig config) {
        destinations = config.services().botService().callbackEndpoints().orElse(List.of()).stream()
                .map(BotCallbacks::localEndpoint).collect(Collectors.toUnmodifiableSet());
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null)).build();
        kid = UUID.randomUUID().toString();
        keys = newSigningKey();
    }

    Map<String, Object> discovery(String serviceUrl) {
        return Map.of("issuer", BotServiceHandler.AUDIENCE, "jwks_uri", serviceUrl + "v3/keys",
                "id_token_signing_alg_values_supported", List.of("RS256"));
    }

    Map<String, Object> jwks() {
        RSAPublicKey rsa = (RSAPublicKey) keys.getPublic();
        return Map.of("keys", List.of(Map.of("kid", kid, "kty", "RSA", "use", "sig", "alg", "RS256",
                "n", unsigned(rsa.getModulus()), "e", unsigned(rsa.getPublicExponent()),
                "endorsements", List.of("msteams"))));
    }

    Outcome deliver(BotConversations.Callback callback) {
        URI endpoint = URI.create(callback.endpoint());
        if (!destinations.contains(endpoint)) {
            return new Outcome(0, "destinationNotAllowed");
        }
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(callback.activity())));
            if (callback.authentication() != Authentication.MISSING) {
                request.header("Authorization", "Bearer " + token(callback));
            }
            int status = client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            return new Outcome(status, status >= 200 && status < 300 ? "delivered" : "rejected");
        } catch (IOException failed) {
            return new Outcome(0, "transportError");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Outcome(0, "interrupted");
        }
    }

    private String token(BotConversations.Callback callback) {
        Authentication mode = callback.authentication();
        long now = Instant.now().getEpochSecond();
        long issued = mode == Authentication.EXPIRED ? now - 3600 : now;
        String audience = mode == Authentication.WRONG_AUDIENCE
                ? "00000000-0000-0000-0000-000000000000" : callback.audience();
        String serviceUrl = text(callback.activity(), "serviceUrl");
        if (mode == Authentication.WRONG_SERVICE_URL) {
            serviceUrl += "different/";
        }
        Map<String, Object> header = Map.of("typ", "JWT", "alg", "RS256", "kid", kid);
        Map<String, Object> claims = Map.of("iss", BotServiceHandler.AUDIENCE, "aud", audience,
                "iat", issued, "nbf", issued, "exp", issued + 300, "serviceurl", serviceUrl);
        String input = BASE64.encodeToString(JSON.writeValueAsBytes(header)) + "."
                + BASE64.encodeToString(JSON.writeValueAsBytes(claims));
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(keys.getPrivate());
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            byte[] signature = signer.sign();
            if (mode == Authentication.INVALID_SIGNATURE) {
                signature[0] ^= 1;
            }
            return input + "." + BASE64.encodeToString(signature);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not sign a Bot Connector callback", failure);
        }
    }

    private static URI localEndpoint(String value) {
        URI uri = BotProtocol.webUri(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !LOOPBACK.contains(uri.getHost())) {
            throw new IllegalArgumentException("Bot callback endpoints must use HTTPS and a literal loopback address");
        }
        return uri;
    }

    private static String unsigned(BigInteger integer) {
        byte[] bytes = integer.toByteArray();
        return BASE64.encodeToString(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static KeyPair newSigningKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not generate the Bot Connector signing key", failure);
        }
    }
}
