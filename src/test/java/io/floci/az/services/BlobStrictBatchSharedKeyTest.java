package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.DEV_KEY;
import static io.floci.az.testing.StorageSigning.hmac;
import static io.floci.az.testing.StorageSigning.now;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * Blob Batch sub-requests under {@code parity-overrides.strict-storage-access}, each Shared Key signed as an Azure SDK
 * signs it: over the sub-request's own verb, x-ms- headers, encoded URL path and decoded query. The canonicalized
 * resource is {@code /{account}} followed by the sub-request's path as sent, so a path-addressed sub-request signs
 * {@code /{account}/{account}/{container}/{blob}} and a host-addressed one {@code /{account}/{container}/{blob}}.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictBatchSharedKeyTest {

    private static final String VERSION = "2025-01-05";
    private static final String HOST = ACCOUNT + ".blob.core.windows.net";
    private static final String BOUNDARY = "batch_" + "sharedkey";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void pathAddressedSubRequestsSignedLikeAnSdkAreDeleted() {
        createContainer("pk-path");
        putBlob("pk-path", "a.txt");
        putBlob("pk-path", "dir/b.txt");

        String response = submitPathAddressed("pk-path",
                part(1, "/" + ACCOUNT + "/pk-path/a.txt", Map.of(), DEV_KEY)
                        + part(2, "/" + ACCOUNT + "/pk-path/dir/b.txt", Map.of(), DEV_KEY));

        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(response, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 202"));
        assertBlobStatus("pk-path", "a.txt", 404);
        assertBlobStatus("pk-path", "dir/b.txt", 404);
    }

    @Test
    void hostAddressedSubRequestsSignedLikeAnSdkAreDeleted() {
        createContainer("pk-host");
        putBlob("pk-host", "a.txt");
        putBlob("pk-host", "dir/b.txt");

        String response = submitHostAddressed("pk-host",
                part(1, "/pk-host/a.txt", Map.of(), DEV_KEY)
                        + part(2, "/pk-host/dir/b.txt", Map.of(), DEV_KEY));

        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(response, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 202"));
        assertBlobStatus("pk-host", "a.txt", 404);
        assertBlobStatus("pk-host", "dir/b.txt", 404);
    }

    /** The signature covers the path as the SDK percent-encoded it: a space, a percent sign and non-ASCII letters. */
    @Test
    void subRequestsForNamesThatNeedEncodingVerifyOnBothAddressings() {
        createContainer("pk-enc");
        String spaced = "with space.txt";
        String percent = "100%.txt";
        String unicode = "dir/ünïcøde-日本.txt";
        putBlob("pk-enc", spaced);
        putBlob("pk-enc", percent);
        putBlob("pk-enc", unicode);

        String pathResponse = submitPathAddressed("pk-enc",
                part(1, "/" + ACCOUNT + "/pk-enc/" + encode(spaced), Map.of(), DEV_KEY)
                        + part(2, "/" + ACCOUNT + "/pk-enc/" + encode(percent), Map.of(), DEV_KEY));
        String hostResponse = submitHostAddressed("pk-enc",
                part(1, "/pk-enc/" + encode(unicode), Map.of(), DEV_KEY));

        assertThat(pathResponse, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(pathResponse, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 202"));
        assertThat(hostResponse, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertBlobStatus("pk-enc", spaced, 404);
        assertBlobStatus("pk-enc", percent, 404);
        assertBlobStatus("pk-enc", unicode, 404);
    }

    /**
     * A sub-request's query is part of what it signs, by decoded value: a snapshot delete verifies and removes only
     * the snapshot, and a {@code versionid} delete passes authentication and reaches the delete itself.
     */
    @Test
    void subRequestsWithSnapshotOrVersionIdQueriesVerify() {
        createContainer("pk-query");
        putBlob("pk-query", "a.txt");
        String snapshot = signed("PUT", "/pk-query/a.txt", Map.of("comp", "snapshot"), DEV_KEY)
                .put("/" + ACCOUNT + "/pk-query/a.txt?comp=snapshot")
                .then().statusCode(201).extract().header("x-ms-snapshot");
        String versionId = "2024-01-01T00:00:00.0000000Z";

        String response = submitPathAddressed("pk-query",
                part(1, "/" + ACCOUNT + "/pk-query/a.txt", Map.of("snapshot", snapshot), DEV_KEY)
                        + part(2, "/" + ACCOUNT + "/pk-query/missing.txt", Map.of("versionid", versionId), DEV_KEY));
        String hostResponse = submitHostAddressed("pk-query",
                part(1, "/pk-query/missing.txt", Map.of("snapshot", snapshot), DEV_KEY));

        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(response, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 404"));
        assertThat(response, containsString("BlobNotFound"));
        assertThat(hostResponse, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 404"));
        assertThat(hostResponse, not(containsString("AuthorizationFailure")));
        assertBlobStatus("pk-query", "a.txt", 200);
    }

    /**
     * A sub-request whose signature does not match fails in its own part only. On the host-addressed endpoint a
     * signature over the path-addressed resource ({@code /{account}/{account}/...}) is such a mismatch.
     */
    @Test
    void aWrongSubRequestSignatureFailsOnlyItsOwnPart() {
        createContainer("pk-wrong");
        putBlob("pk-wrong", "a.txt");
        putBlob("pk-wrong", "b.txt");
        putBlob("pk-wrong", "c.txt");
        String good = part(1, "/pk-wrong/a.txt", Map.of(), DEV_KEY);
        String wrong = partSignedOver(2, "/pk-wrong/b.txt", "/" + ACCOUNT + "/pk-wrong/b.txt", Map.of(), DEV_KEY);
        String alsoGood = part(3, "/pk-wrong/c.txt", Map.of(), DEV_KEY);

        String response = submitHostAddressed("pk-wrong", good + wrong + alsoGood);

        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(response, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 403"));
        assertThat(response, containsString("Content-ID: 3\r\n\r\nHTTP/1.1 202"));
        assertBlobStatus("pk-wrong", "a.txt", 404);
        assertBlobStatus("pk-wrong", "b.txt", 200);
        assertBlobStatus("pk-wrong", "c.txt", 404);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** One Blob Delete part addressed at {@code target} (an encoded path), signed over that same path. */
    private static String part(int contentId, String target, Map<String, String> query, String key) {
        return partSignedOver(contentId, target, target, query, key);
    }

    /**
     * One Blob Delete part addressed at {@code target}, signed over {@code signedPath}, with the headers the SDKs put
     * on a sub-request: {@code x-ms-date}, {@code x-ms-version}, {@code x-ms-client-request-id} and a zero
     * {@code Content-Length}, which a 2015-02-21 or later signature leaves empty.
     */
    private static String partSignedOver(int contentId, String target, String signedPath, Map<String, String> query,
                                         String key) {
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION,
                "x-ms-client-request-id", UUID.randomUUID().toString()));
        StringBuilder part = new StringBuilder("--").append(BOUNDARY).append("\r\n")
                .append("Content-Type: application/http\r\n")
                .append("Content-Transfer-Encoding: binary\r\n")
                .append("Content-ID: ").append(contentId).append("\r\n\r\n")
                .append("DELETE ").append(target).append(queryString(query)).append(" HTTP/1.1\r\n");
        msHeaders.forEach((n, v) -> part.append(n).append(": ").append(v).append("\r\n"));
        part.append("Content-Length: 0\r\n");
        part.append("Authorization: ")
                .append(sharedKey("DELETE", msHeaders, signedPath, query, "", "", key))
                .append("\r\n");
        return part.append("\r\n").toString();
    }

    private static String submitPathAddressed(String container, String parts) {
        byte[] body = (parts + "--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return batchRequest("/" + ACCOUNT + "/" + container, body)
                .post("/" + ACCOUNT + "/" + container + "?restype=container&comp=batch")
                .then().statusCode(202).extract().asString();
    }

    private static String submitHostAddressed(String container, String parts) {
        byte[] body = (parts + "--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return batchRequest("/" + container, body)
                .header("Host", HOST)
                .post("/" + container + "?restype=container&comp=batch")
                .then().statusCode(202).extract().asString();
    }

    /** The batch request itself, Shared Key signed over {@code resource}, the URL path after {@code /{account}}. */
    private static RequestSpecification batchRequest(String resource, byte[] body) {
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION));
        String contentType = "multipart/mixed; boundary=" + BOUNDARY;
        String authorization = sharedKey("POST", msHeaders, resource,
                Map.of("restype", "container", "comp", "batch"), Integer.toString(body.length), contentType, DEV_KEY);
        RequestSpecification spec = plain();
        msHeaders.forEach(spec::header);
        return spec.header("Authorization", authorization).contentType(contentType).body(body);
    }

    private static void createContainer(String name) {
        signed("PUT", "/" + name, Map.of("restype", "container"), DEV_KEY)
                .put("/" + ACCOUNT + "/" + name + "?restype=container").then().statusCode(201);
    }

    private static void putBlob(String container, String blob) {
        String path = "/" + container + "/" + encode(blob);
        byte[] body = blob.getBytes(StandardCharsets.UTF_8);
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION,
                "x-ms-blob-type", "BlockBlob"));
        String authorization = sharedKey("PUT", msHeaders, "/" + ACCOUNT + path, Map.of(),
                Integer.toString(body.length), "application/octet-stream", DEV_KEY);
        RequestSpecification spec = plain();
        msHeaders.forEach(spec::header);
        spec.header("Authorization", authorization).contentType("application/octet-stream").body(body)
                .put("/" + ACCOUNT + path).then().statusCode(201);
    }

    private static void assertBlobStatus(String container, String blob, int status) {
        String path = "/" + container + "/" + encode(blob);
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION));
        RequestSpecification spec = plain();
        msHeaders.forEach(spec::header);
        spec.header("Authorization", sharedKey("HEAD", msHeaders, "/" + ACCOUNT + path, Map.of(), "", "", DEV_KEY))
                .head("/" + ACCOUNT + path).then().statusCode(status);
    }

    /** A request with no body, signed over the path-addressed resource {@code /{account}/{account}{resource}}. */
    private static RequestSpecification signed(String method, String resource, Map<String, String> query, String key) {
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION));
        RequestSpecification spec = plain();
        msHeaders.forEach(spec::header);
        return spec.header("Authorization",
                sharedKey(method, msHeaders, "/" + ACCOUNT + resource, query, "", "", key));
    }

    /** RestAssured sending paths and content types exactly as given: the paths here are already encoded. */
    private static RequestSpecification plain() {
        return given().urlEncodingEnabled(false).config(RestAssured.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
    }

    /**
     * The Shared Key {@code Authorization} value, as the SDKs build it: {@code path} is the URL's encoded path, after
     * {@code /{account}}, and the query is canonicalized by lowercased name and decoded value.
     */
    private static String sharedKey(String method, TreeMap<String, String> msHeaders, String path,
                                    Map<String, String> query, String contentLength, String contentType, String key) {
        StringBuilder toSign = new StringBuilder(method).append('\n')
                .append("\n\n").append(contentLength).append("\n\n").append(contentType)
                .append("\n\n\n\n\n\n\n");
        msHeaders.forEach((n, v) -> toSign.append(n).append(':').append(v).append('\n'));
        toSign.append('/').append(ACCOUNT).append(path);
        new TreeMap<>(query).forEach((n, v) -> toSign.append('\n').append(n).append(':').append(v));
        return "SharedKey " + ACCOUNT + ":" + hmac(key, toSign.toString());
    }

    /** A blob name percent-encoded per segment, as the SDKs put it in a URL path: slashes kept, spaces as %20. */
    private static String encode(String blob) {
        return URLEncoder.encode(blob, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
    }

    private static String queryString(Map<String, String> query) {
        Map<String, String> ordered = new LinkedHashMap<>(new TreeMap<>(query));
        StringBuilder result = new StringBuilder();
        ordered.forEach((name, value) -> result.append(result.isEmpty() ? "?" : "&").append(name).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return result.toString();
    }
}
