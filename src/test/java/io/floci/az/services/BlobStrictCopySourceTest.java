package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.accountSas;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code parity-overrides.strict-storage-access}: the From URL operations read a private copy source with the Bearer
 * token in {@code x-ms-copy-source-authorization}, whatever credential the destination request carries.
 * Asynchronous Copy Blob takes no such header.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictCopySourceTest {

    private static final String SOURCE = "http://localhost/" + ACCOUNT + "/cs-src/a.txt";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).put("/" + ACCOUNT + "/cs-src?restype=container").then().statusCode(201);
        given().auth().oauth2(token).put("/" + ACCOUNT + "/cs-dst?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("source".getBytes())
                .put("/" + ACCOUNT + "/cs-src/a.txt").then().statusCode(201);
    }

    @Test
    void putBlobFromUrlReadsAPrivateSourceWithTheCopySourceBearerToken() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", "Bearer " + tokenFor("https://storage.azure.com"))
                .put("/" + ACCOUNT + "/cs-dst/by-token.txt").then().statusCode(201);
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", "Bearer junk")
                .put("/" + ACCOUNT + "/cs-dst/by-junk.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization",
                        "Bearer " + tokenFor("https://othersacct.blob.core.windows.net"))
                .put("/" + ACCOUNT + "/cs-dst/other-account.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
    }

    @Test
    void copyBlobFromUrlTakesTheCopySourceBearerTokenButAsynchronousCopyBlobDoesNot() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String token = "Bearer " + tokenFor("https://" + ACCOUNT + ".blob.core.windows.net");

        given().queryParams(destination).header("x-ms-requires-sync", "true").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", token)
                .put("/" + ACCOUNT + "/cs-dst/sync.txt").then().statusCode(202);
        given().queryParams(destination).header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", token)
                .put("/" + ACCOUNT + "/cs-dst/async.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
    }
}
