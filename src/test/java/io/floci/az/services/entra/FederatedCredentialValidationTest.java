package io.floci.az.services.entra;

import io.floci.az.services.aks.AksClusterManager;
import io.floci.az.services.aks.AksOidcKeyProvider;
import io.floci.az.testing.ClientCredentialValidationProfile;
import io.floci.core.json.CoreJackson;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@QuarkusTest
@TestProfile(ClientCredentialValidationProfile.class)
class FederatedCredentialValidationTest {
    private static final String BASE = "/subscriptions/sub-fic/resourceGroups/rg/providers/";
    private static final String CLUSTER = BASE + "Microsoft.ContainerService/managedClusters/fic?api-version=2024-04-01";
    private static final String IDENTITY = BASE + "Microsoft.ManagedIdentity/userAssignedIdentities/fic";
    private static final String VERSION = "?api-version=2023-01-31";
    private static final String SUBJECT = "system:serviceaccount:default:default";
    private static final String AUDIENCE = "api://AzureADTokenExchange";
    private static final String TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    @InjectMock AksClusterManager manager;
    @Inject AksOidcKeyProvider keys;
    @Inject SigningKeyProvider entraKeys;
    private String client;

    @AfterEach
    void cleanup() {
        given().delete(CLUSTER);
        given().delete(IDENTITY + VERSION);
    }

    @Test
    void onlySignedAssertionsMatchingOneCredentialAreAccepted() throws Exception {
        String issuer = given().contentType("application/json").body("""
                {"location":"eastus","properties":{"oidcIssuerProfile":{"enabled":true}}}
                """).put(CLUSTER).then().statusCode(201).extract().path("properties.oidcIssuerProfile.issuerURL");
        Response identity = given().contentType("application/json").body("{}").put(IDENTITY + VERSION)
                .then().statusCode(201).extract().response();
        client = identity.path("properties.clientId");
        String principal = identity.path("properties.principalId");
        long now = Instant.now().getEpochSecond();
        String valid = sign(keys.privateKey(), issuer, SUBJECT, AUDIENCE, now);
        rejected(exchange(valid, TYPE));
        given().contentType("application/json").body("""
                {"properties":{"issuer":"%s","subject":"%s","audiences":["%s"]}}
                """.formatted(issuer, SUBJECT, AUDIENCE))
                .put(IDENTITY + "/federatedIdentityCredentials/default" + VERSION).then().statusCode(201);
        String access = exchange(valid, TYPE).then().statusCode(200)
                .body("access_token", not(emptyOrNullString())).extract().path("access_token");
        assertEquals(principal, claims(access).path("oid").asString());
        assertEquals(principal, claims(access).path("sub").asString());
        exchange(sign(keys.privateKey(), issuer, SUBJECT, List.of("other", AUDIENCE), now), null)
                .then().statusCode(200);
        rejected(exchange(valid, "wrong-type"));
        rejected(exchange("not-a-jwt", TYPE));
        rejected(exchange("e30.invalid.invalid", TYPE));
        rejected(exchange(sign(keys.privateKey(), issuer, SUBJECT + "x", AUDIENCE, now), TYPE));
        rejected(exchange(sign(keys.privateKey(), issuer + "x", SUBJECT, AUDIENCE, now), TYPE));
        rejected(exchange(sign(keys.privateKey(), issuer, SUBJECT, "wrong", now), TYPE));
        rejected(exchange(sign(keys.privateKey(), issuer, SUBJECT, AUDIENCE, now - 900), TYPE));
        rejected(exchange(sign(keys.privateKey(), issuer, SUBJECT, AUDIENCE, now + 900), TYPE));
        rejected(exchange(sign(entraKeys.privateKey(), issuer, SUBJECT, AUDIENCE, now), TYPE));
    }

    @Test
    void anAssertionSignedByTheLocalKeyWithAForeignIssuerIsRejected() throws Exception {
        client = given().contentType("application/json").body("{}").put(IDENTITY + VERSION)
                .then().statusCode(201).extract().path("properties.clientId");
        String foreign = "https://issuer.example/external/";
        given().contentType("application/json").body("""
                {"properties":{"issuer":"%s","subject":"%s","audiences":["%s"]}}
                """.formatted(foreign, SUBJECT, AUDIENCE))
                .put(IDENTITY + "/federatedIdentityCredentials/default" + VERSION).then().statusCode(201);
        long now = Instant.now().getEpochSecond();
        rejected(exchange(sign(keys.privateKey(), foreign, SUBJECT, AUDIENCE, now), TYPE));
    }

    @Test
    void togglingIssuerRestartsTheContainer() {
        for (boolean enabled : List.of(false, true, true, false)) {
            given().contentType("application/json").body("""
                    {"location":"eastus","properties":{"oidcIssuerProfile":{"enabled":%s}}}
                    """.formatted(enabled)).put(CLUSTER).then().statusCode(anyOf(is(200), is(201)))
                    .body("properties.provisioningState", is("Creating"));
        }
        verify(manager, times(3)).startCluster(any());
    }

    private Response exchange(String assertion, String type) {
        var request = given().contentType("application/x-www-form-urlencoded")
                .formParam("client_id", client).formParam("grant_type", "client_credentials")
                .formParam("scope", "https://management.azure.com/.default").formParam("client_assertion", assertion);
        if (type != null) request.formParam("client_assertion_type", type);
        return request.post("/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token");
    }

    private static JsonNode claims(String token) throws Exception {
        return CoreJackson.isoDateMapper().readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }

    private static void rejected(Response response) {
        response.then().statusCode(400).body("error", is("invalid_client"))
                .body("error_description", startsWith("AADSTS70021: No matching federated identity record found for presented assertion."));
    }

    private static String sign(PrivateKey key, String issuer, String subject, Object audience, long start) throws Exception {
        var json = CoreJackson.isoDateMapper();
        var url = Base64.getUrlEncoder().withoutPadding();
        String header = url.encodeToString(json.writeValueAsBytes(Map.of("alg", "RS256", "kid", "other")));
        String payload = url.encodeToString(json.writeValueAsBytes(Map.of("iss", issuer, "sub", subject,
                "aud", audience, "nbf", start, "exp", start + 300)));
        String input = header + "." + payload;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + url.encodeToString(signature.sign());
    }
}
