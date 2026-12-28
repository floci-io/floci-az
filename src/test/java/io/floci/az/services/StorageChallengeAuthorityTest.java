package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;

/**
 * The authority a storage Bearer challenge names: the host the caller reached for a path-style request, the
 * emulator's own base URL for one routed by its host.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class StorageChallengeAuthorityTest {

    private static final String PROXY_HOST = ACCOUNT + ".proxy.example";
    private static final String SIGN_IN =
            "/00000000-0000-0000-0000-000000000002/oauth2/authorize resource_id=https://storage.azure.com";
    private static final Matcher<String> OWN_CHALLENGE = matchesPattern(
            "Bearer authorization_uri=http://localhost:\\d+/00000000-0000-0000-0000-000000000002/oauth2/authorize "
                    + "resource_id=https://storage\\.azure\\.com");

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/c?restype=container", "-queue/q", "-table/Tables"})
    void aPathStyleRequestOnAHostStartingWithTheAccountKeepsThatHost(String path) {
        given().header("Host", PROXY_HOST).auth().oauth2("anything")
                .get("/" + ACCOUNT + path).then().statusCode(401)
                .header("WWW-Authenticate", equalTo("Bearer authorization_uri=http://" + PROXY_HOST + SIGN_IN));
    }

    @Test
    void aPathStyleRequestForwardedAsHttpsKeepsHttpsOnThatHost() {
        given().header("Host", PROXY_HOST).header("X-Forwarded-Proto", "https").auth().oauth2("anything")
                .get("/" + ACCOUNT + "/c?restype=container").then().statusCode(401)
                .header("WWW-Authenticate", equalTo("Bearer authorization_uri=https://" + PROXY_HOST + SIGN_IN));
    }

    @ParameterizedTest
    @ValueSource(strings = {".blob.core.windows.net", ".blob.localhost"})
    void aHostStyleRequestSignsInAtTheEmulatorsOwnBaseUrl(String hostSuffix) {
        // A container named like the account makes the path look path-style; only the routing tells them apart.
        given().header("Host", ACCOUNT + hostSuffix).auth().oauth2("anything")
                .get("/" + ACCOUNT + "?restype=container").then().statusCode(401)
                .header("WWW-Authenticate", OWN_CHALLENGE);
    }

    @Test
    void aSubRequestOfAHostStyleBatchSignsInAtTheEmulatorsOwnBaseUrl() {
        String host = ACCOUNT + ".blob.core.windows.net";
        String body = "--batch_1\r\n"
                + "Content-Type: application/http\r\n"
                + "Content-Transfer-Encoding: binary\r\n"
                + "Content-ID: 1\r\n\r\n"
                + "DELETE /batch-c/a.txt HTTP/1.1\r\n"
                + "x-ms-version: 2025-01-05\r\n"
                + "Authorization: Bearer anything\r\n\r\n"
                + "--batch_1--\r\n";
        given().header("Host", host).auth().oauth2(tokenFor("https://storage.azure.com"))
                .put("/batch-c?restype=container").then().statusCode(201);

        String response = given().config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .header("Host", host).auth().oauth2(tokenFor("https://storage.azure.com"))
                .contentType("multipart/mixed; boundary=batch_1").body(body.getBytes())
                .post("/batch-c?restype=container&comp=batch").then().statusCode(202).extract().asString();

        assertThat(response, containsString("HTTP/1.1 401"));
        assertThat(response, containsString("Bearer authorization_uri=http://localhost:"));
    }
}
