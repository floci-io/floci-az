package io.floci.az.services;

import io.floci.az.services.entra.EntraStore;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code parity-overrides.strict-storage-access} with the China cloud as the default: a Bearer token for the
 * account's China blob or dfs endpoint is accepted, one for its public cloud endpoint is not.
 */
@QuarkusTest
@TestProfile(BlobStrictSovereignCloudTest.ChinaCloudProfile.class)
class BlobStrictSovereignCloudTest {

    public static class ChinaCloudProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.parity-overrides.strict-storage-access", "true",
                    "floci-az.cloud.default", "AzureChinaCloud");
        }
    }

    private static final String ACCOUNT = "devstoreaccount1";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void theChinaBlobAndDfsEndpointAudiencesAreAccepted() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".blob.core.chinacloudapi.cn"))
                .put("/" + ACCOUNT + "/china-blob?restype=container").then().statusCode(201);
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".dfs.core.chinacloudapi.cn"))
                .put("/" + ACCOUNT + "/china-dfs?restype=container").then().statusCode(201);
        given().auth().oauth2(tokenFor("https://storage.azure.com"))
                .put("/" + ACCOUNT + "/china-resource?restype=container").then().statusCode(201);
    }

    @Test
    void thePublicBlobEndpointAudienceIsRefused() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".blob.core.windows.net"))
                .put("/" + ACCOUNT + "/public-blob?restype=container").then().statusCode(401)
                .body(containsString("InvalidAuthenticationInfo"));
    }

    @Test
    void aBatchSubRequestIsCheckedInTheCloudTheBatchAddresses() {
        String publicHost = ACCOUNT + ".blob.core.windows.net";
        String token = tokenFor("https://" + publicHost);
        given().header("Host", publicHost).auth().oauth2(token).put("/scope-c?restype=container")
                .then().statusCode(201);
        given().header("Host", publicHost).auth().oauth2(token).header("x-ms-blob-type", "BlockBlob")
                .body("x".getBytes()).put("/scope-c/a.txt").then().statusCode(201);
        String boundary = "batch_scope";
        String body = "--" + boundary + "\r\n"
                + "Content-Type: application/http\r\n"
                + "Content-Transfer-Encoding: binary\r\n"
                + "Content-ID: 1\r\n\r\n"
                + "DELETE /scope-c/a.txt HTTP/1.1\r\n"
                + "x-ms-version: 2025-01-05\r\n"
                + "Authorization: Bearer " + token + "\r\n\r\n"
                + "--" + boundary + "--\r\n";

        String response = given().config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .header("Host", publicHost).auth().oauth2(token)
                .contentType("multipart/mixed; boundary=" + boundary).body(body.getBytes())
                .post("/scope-c?restype=container&comp=batch").then().statusCode(202).extract().asString();

        // Without the batch's scope the sub-request fell back to the default (China) cloud and refused the token.
        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
    }

    private static String tokenFor(String resource) {
        return given().formParam("grant_type", "client_credentials")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", resource + "/.default")
                .when().post("/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token")
                .then().statusCode(200).extract().path("access_token");
    }
}
