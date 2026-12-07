package io.floci.az.services;

import io.floci.az.services.entra.EntraStore;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code parity-overrides.strict-storage-access} with the China cloud as the default: a Bearer token for the
 * account's China queue endpoint is accepted, one for its public cloud endpoint is not.
 */
@QuarkusTest
@TestProfile(QueueStrictSovereignCloudTest.ChinaCloudProfile.class)
class QueueStrictSovereignCloudTest {

    public static class ChinaCloudProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.parity-overrides.strict-storage-access", "true",
                    "floci-az.cloud.default", "AzureChinaCloud");
        }
    }

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String ENDPOINT = "/" + ACCOUNT + "-queue";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void theChinaQueueEndpointAudienceIsAccepted() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".queue.core.chinacloudapi.cn"))
                .put(ENDPOINT + "/china-q").then().statusCode(201);
        given().auth().oauth2(tokenFor("https://storage.azure.com"))
                .put(ENDPOINT + "/resource-q").then().statusCode(201);
    }

    @Test
    void thePublicQueueEndpointAudienceIsRefused() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".queue.core.windows.net"))
                .put(ENDPOINT + "/public-q").then().statusCode(401)
                .body(containsString("InvalidAuthenticationInfo"));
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
