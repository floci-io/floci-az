package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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

    /**
     * Azure reads a copy source itself, over the scheme of the source URL, so a source SAS signed for HTTPS only fails
     * on an {@code http://} source URL.
     */
    @Test
    void aCopySourceSasForHttpsOnlyNeedsAnHttpsSourceUrl() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String httpsOnly = queryString(accountSas("b", "o", "r").protocol("https").query());
        String path = "/" + ACCOUNT + "/cs-src/a.txt";

        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", "http://localhost" + path + "?" + httpsOnly)
                .put("/" + ACCOUNT + "/cs-dst/over-http.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", "https://localhost" + path + "?" + httpsOnly)
                .put("/" + ACCOUNT + "/cs-dst/over-https.txt").then().statusCode(201);
    }

    /** A copy source given as a path is read over the copy request's own scheme. */
    @Test
    void aPathCopySourceSasForHttpsOnlyTakesTheCopyRequestsScheme() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String source = "/" + ACCOUNT + "/cs-src/a.txt?"
                + queryString(accountSas("b", "o", "r").protocol("https").query());

        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", source)
                .put("/" + ACCOUNT + "/cs-dst/relative-http.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("X-Forwarded-Proto", "https")
                .header("x-ms-copy-source", source)
                .put("/" + ACCOUNT + "/cs-dst/relative-https.txt").then().statusCode(201);
    }

    private static String queryString(Map<String, String> query) {
        StringBuilder result = new StringBuilder();
        query.forEach((name, value) -> result.append(result.isEmpty() ? "" : "&").append(name).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return result.toString();
    }
}
