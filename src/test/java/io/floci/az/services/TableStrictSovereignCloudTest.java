package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessChinaCloudProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;

/**
 * {@code parity-overrides.strict-storage-access} with the China cloud as the default: a Bearer token for the
 * account's China table endpoint is accepted, one for its public cloud endpoint is not.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessChinaCloudProfile.class)
class TableStrictSovereignCloudTest {

    private static final String ENDPOINT = "/" + ACCOUNT + "-table";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void theChinaTableEndpointAudienceIsAccepted() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".table.core.chinacloudapi.cn"))
                .get(ENDPOINT + "/Tables").then().statusCode(200);
        given().auth().oauth2(tokenFor("https://storage.azure.com"))
                .get(ENDPOINT + "/Tables").then().statusCode(200);
    }

    @Test
    void thePublicTableEndpointAudienceIsRefused() {
        given().auth().oauth2(tokenFor("https://" + ACCOUNT + ".table.core.windows.net"))
                .get(ENDPOINT + "/Tables").then().statusCode(401)
                .body(containsString("InvalidAuthenticationInfo"))
                .header("WWW-Authenticate", matchesPattern(
                        "Bearer authorization_uri=http://localhost:\\d+"
                                + "/00000000-0000-0000-0000-000000000002/oauth2/authorize "
                                + "resource_id=https://storage\\.azure\\.com"));
    }
}
