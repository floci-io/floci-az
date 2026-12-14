package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.accountSas;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code parity-overrides.strict-storage-access}: a SAS signed for HTTPS only ({@code spr=https}) is refused over
 * plain HTTP with {@code AuthorizationProtocolMismatch}, in each storage service. A request a TLS-terminating proxy
 * forwards with {@code X-Forwarded-Proto: https} counts as HTTPS.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class StrictStorageSasProtocolTest {

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void aBlobSasForHttpsOnlyIsRefusedOverHttp() {
        Map<String, String> httpsOnly = accountSas("b", "s", "l").protocol("https").query();

        given().queryParams(httpsOnly).get("/" + ACCOUNT + "?comp=list")
                .then().statusCode(403).body(containsString("AuthorizationProtocolMismatch"));
        given().queryParams(httpsOnly).header("X-Forwarded-Proto", "https").get("/" + ACCOUNT + "?comp=list")
                .then().statusCode(200);
        given().queryParams(accountSas("b", "s", "l").protocol("https,http").query())
                .get("/" + ACCOUNT + "?comp=list").then().statusCode(200);
    }

    @Test
    void aQueueSasForHttpsOnlyIsRefusedOverHttp() {
        String queues = "/" + ACCOUNT + "-queue?comp=list";
        Map<String, String> httpsOnly = accountSas("q", "s", "l").protocol("https").query();

        given().queryParams(httpsOnly).get(queues)
                .then().statusCode(403).body(containsString("AuthorizationProtocolMismatch"));
        given().queryParams(httpsOnly).header("X-Forwarded-Proto", "https").get(queues).then().statusCode(200);
    }

    @Test
    void aTableSasForHttpsOnlyIsRefusedOverHttp() {
        String tables = "/" + ACCOUNT + "-table/Tables";
        Map<String, String> httpsOnly = accountSas("t", "c", "l").protocol("https").query();

        given().queryParams(httpsOnly).get(tables)
                .then().statusCode(403).body(containsString("AuthorizationProtocolMismatch"));
        given().queryParams(httpsOnly).header("X-Forwarded-Proto", "https").get(tables).then().statusCode(200);
    }
}
