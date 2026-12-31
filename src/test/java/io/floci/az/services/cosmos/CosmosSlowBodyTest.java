package io.floci.az.services.cosmos;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

/** A client sending a valid document body slowly must not block other item requests. */
@QuarkusTest
class CosmosSlowBodyTest {

    private static final String BASE = "/slowbodyacct-cosmos";
    private static final String DOCS = BASE + "/dbs/db/colls/items/docs";
    private static final String PARTITION_KEY = "[\"p\"]";

    @BeforeEach
    void setup() {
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

    @Test
    void slowCreateUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("POST", DOCS,
                "{\"id\":\"slow\",\"pk\":\"p\",", "\"value\":42}", "HTTP/1.1 201");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/slow")
                .then().statusCode(200).body("value", is(42));
    }

    @Test
    void slowReplaceUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("PUT", DOCS + "/target",
                "{\"id\":\"target\",\"pk\":\"p\",", "\"value\":99}", "HTTP/1.1 200");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/target")
                .then().statusCode(200).body("value", is(99));
    }

    @Test
    void slowPatchUploadDoesNotBlockReadingAnotherItem() throws Exception {
        assertSlowUploadDoesNotBlockRead("PATCH", DOCS + "/target",
                "{\"operations\":[{\"op\":\"set\",", "\"path\":\"/value\",\"value\":77}]}", "HTTP/1.1 200");

        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .get(DOCS + "/target")
                .then().statusCode(200).body("value", is(77));
    }

    private static void assertSlowUploadDoesNotBlockRead(String method, String path,
            String firstHalf, String secondHalf, String expectedStatusPrefix) throws Exception {
        byte[] firstBytes = firstHalf.getBytes(StandardCharsets.UTF_8);
        byte[] secondBytes = secondHalf.getBytes(StandardCharsets.UTF_8);
        int totalLength = firstBytes.length + secondBytes.length;

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            String headers = method + " " + path + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Content-Type: application/json\r\n"
                    + "x-ms-documentdb-partitionkey: " + PARTITION_KEY + "\r\n"
                    + "Content-Length: " + totalLength + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(firstBytes);
            out.flush();

            // Give the server a moment to enter the handler and block reading the body stream.
            Thread.sleep(100);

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
            executor.shutdownNow();
        }
    }
}
