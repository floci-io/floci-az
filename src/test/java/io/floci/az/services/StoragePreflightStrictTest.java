package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@link StoragePreflightContract} under {@code strict-storage-access}: the gates refuse anonymous writes and every
 * anonymous Queue and Table call, yet a preflight still passes, and the refusal itself carries
 * {@code Access-Control-Allow-Origin} so a browser lets the page read the error.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class StoragePreflightStrictTest extends StoragePreflightContract {

    @Test
    void aRefusedAnonymousBlobWriteCarriesTheAllowOrigin() {
        given().header("Origin", ORIGIN).header("x-ms-blob-type", "BlockBlob").body("y".getBytes())
                .put(BLOB).then().statusCode(401)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN))
                .body(containsString("NoAuthenticationInformation"));
    }

    @Test
    void aRefusedAnonymousQueueCallCarriesTheAllowOrigin() {
        given().header("Origin", ORIGIN).get(QUEUE + "/messages").then().statusCode(401)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN))
                .body(containsString("NoAuthenticationInformation"));
    }

    @Test
    void aRefusedAnonymousTableCallCarriesTheAllowOrigin() {
        given().header("Origin", ORIGIN).get(TABLE).then().statusCode(401)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN))
                .body(containsString("NoAuthenticationInformation"));
    }
}
