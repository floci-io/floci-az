package io.floci.az.services.cosmos;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A client sending a valid document body slowly must not block other item requests. */
@QuarkusTest
class CosmosSlowBodyTest {

    private static final String BASE = "/slowbodyacct-cosmos";
    private static final String DOCS = BASE + "/dbs/db/colls/items/docs";
    private static final String MISSING_DOCS = BASE + "/dbs/db/colls/missing/docs";
    private static final String PARTITION_KEY = "[\"p\"]";

    @Inject
    CosmosHandler cosmos;

    @BeforeEach
    void setup() {
        cosmos.setBodyStreamDecoratorForTest(null);
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"db\"}")
                .post(BASE + "/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"items\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}")
                .post(BASE + "/dbs/db/colls").then().statusCode(201);
        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body("{\"id\":\"existing\",\"pk\":\"p\",\"value\":1}")
                .post(DOCS).then().statusCode(201);
        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body("{\"id\":\"target\",\"pk\":\"p\",\"value\":1}")
                .post(DOCS).then().statusCode(201);
    }

    @AfterEach
    void cleanup() {
        cosmos.setBodyStreamDecoratorForTest(null);
    }

    @Test
    void slowCreateUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("POST", DOCS, Map.of(),
                "{\"id\":\"slow\",\"pk\":\"p\",", "\"value\":42}", "HTTP/1.1 201");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/slow")
                .then().statusCode(200).body("value", is(42));
    }

    @Test
    void slowReplaceUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("PUT", DOCS + "/target", Map.of(),
                "{\"id\":\"target\",\"pk\":\"p\",", "\"value\":99}", "HTTP/1.1 200");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/target")
                .then().statusCode(200).body("value", is(99));
    }

    @Test
    void slowPatchUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("PATCH", DOCS + "/target", Map.of(),
                "{\"operations\":[{\"op\":\"set\",", "\"path\":\"/value\",\"value\":77}]}", "HTTP/1.1 200");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/target")
                .then().statusCode(200).body("value", is(77));
    }

    @Test
    void slowBatchUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("POST", DOCS,
                Map.of("x-ms-cosmos-is-batch-request", "true"),
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"batched\",",
                "\"pk\":\"p\",\"value\":55}}]", "HTTP/1.1 200");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/batched")
                .then().statusCode(200).body("value", is(55));
    }

    @Test
    void malformedUploadToMissingContainerReturns404BeforeClientFinishesUpload() throws Exception {
        assertEarlySocketRefusal("POST", MISSING_DOCS, Map.of(), "{\"id\":", "HTTP/1.1 404");
        assertEarlySocketRefusal("PUT", MISSING_DOCS + "/one", Map.of(), "{\"id\":", "HTTP/1.1 404");
    }

    @Test
    void malformedPatchWithStaleEtagReturns412BeforeClientFinishesUpload() throws Exception {
        assertEarlySocketRefusal("PATCH", DOCS + "/target",
                Map.of("If-Match", "\"stale\""), "{\"operations\":[", "HTTP/1.1 412");
    }

    @Test
    void chunkedUploadOverLimitReturns413WithoutWaitingForTheRest() throws Exception {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            String headers = "POST " + DOCS + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Content-Type: application/json\r\n"
                    + "x-ms-documentdb-partitionkey: " + PARTITION_KEY + "\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            writeChunk(out, "{\"id\":\"big\",\"pk\":\"p\",\"blob\":\"");
            String chunk = "x".repeat(64 * 1024);
            int chunksToExceed = (CosmosHandler.MAX_ITEM_BYTES / chunk.length()) + 1;
            for (int i = 0; i < chunksToExceed; i++) {
                writeChunk(out, chunk);
            }
            // Deliberately do not send the terminating 0-length chunk: server must refuse without draining.
            out.flush();

            String statusLine = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertThat(statusLine, startsWith("HTTP/1.1 413"));
        }
    }

    private void assertSlowUploadDoesNotBlockRead(String method, String path, Map<String, String> extraHeaders,
            String firstHalf, String secondHalf, String expectedStatusPrefix) throws Exception {
        byte[] firstBytes = firstHalf.getBytes(StandardCharsets.UTF_8);
        byte[] secondBytes = secondHalf.getBytes(StandardCharsets.UTF_8);
        int totalLength = firstBytes.length + secondBytes.length;

        CountDownLatch waitingForSuffix = new CountDownLatch(1);
        cosmos.setBodyStreamDecoratorForTest(in -> new PrefixWaitSignalingStream(in, firstBytes.length,
                waitingForSuffix));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            StringBuilder headers = new StringBuilder();
            headers.append(method).append(" ").append(path).append(" HTTP/1.1\r\n")
                    .append("Host: localhost\r\n")
                    .append("Content-Type: application/json\r\n")
                    .append("x-ms-documentdb-partitionkey: ").append(PARTITION_KEY).append("\r\n");
            extraHeaders.forEach((name, value) -> headers.append(name).append(": ").append(value).append("\r\n"));
            headers.append("Content-Length: ").append(totalLength).append("\r\n")
                    .append("Connection: close\r\n\r\n");
            out.write(headers.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(firstBytes);
            out.flush();

            assertTrue(waitingForSuffix.await(5, TimeUnit.SECONDS),
                    "upload handler did not consume the prefix and block waiting for more bytes");

            Future<Integer> readStatus = executor.submit(() -> given()
                    .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                    .get(DOCS + "/existing")
                    .statusCode());

            assertThat(readStatus.get(3, TimeUnit.SECONDS), is(200));

            out.write(secondBytes);
            out.flush();

            String statusLine = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertThat(statusLine, startsWith(expectedStatusPrefix));
        } finally {
            cosmos.setBodyStreamDecoratorForTest(null);
            executor.shutdownNow();
        }
    }

    private static void assertEarlySocketRefusal(String method, String path, Map<String, String> extraHeaders,
            String partialMalformedBody, String expectedStatusPrefix) throws Exception {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            StringBuilder headers = new StringBuilder();
            headers.append(method).append(" ").append(path).append(" HTTP/1.1\r\n")
                    .append("Host: localhost\r\n")
                    .append("Content-Type: application/json\r\n")
                    .append("x-ms-documentdb-partitionkey: ").append(PARTITION_KEY).append("\r\n");
            extraHeaders.forEach((name, value) -> headers.append(name).append(": ").append(value).append("\r\n"));
            headers.append("Content-Length: ").append(10 * 1024 * 1024).append("\r\n")
                    .append("Connection: close\r\n\r\n");
            out.write(headers.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(partialMalformedBody.getBytes(StandardCharsets.UTF_8));
            out.flush();

            String statusLine = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertThat(statusLine, startsWith(expectedStatusPrefix));
        }
    }

    private static void writeChunk(OutputStream out, String data) throws IOException {
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        out.write((Integer.toHexString(bytes.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    /** Signals once the reader has consumed the full prefix and invokes another read waiting for more bytes. */
    private static final class PrefixWaitSignalingStream extends FilterInputStream {
        private final int prefixLength;
        private final CountDownLatch waitingForMore;
        private int readSoFar;

        PrefixWaitSignalingStream(InputStream in, int prefixLength, CountDownLatch waitingForMore) {
            super(in);
            this.prefixLength = prefixLength;
            this.waitingForMore = waitingForMore;
        }

        @Override
        public int read() throws IOException {
            if (readSoFar >= prefixLength) {
                waitingForMore.countDown();
            }
            int b = super.read();
            if (b >= 0) {
                readSoFar++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (readSoFar >= prefixLength) {
                waitingForMore.countDown();
            }
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                readSoFar += n;
            }
            return n;
        }
    }
}
