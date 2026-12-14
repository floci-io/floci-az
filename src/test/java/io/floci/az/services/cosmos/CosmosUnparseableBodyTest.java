package io.floci.az.services.cosmos;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

/** A document write whose body does not parse is refused and changes nothing. */
@QuarkusTest
class CosmosUnparseableBodyTest {

    private static final String BASE = "/badbodyacct-cosmos";
    // Partitioned on /id: an empty document still matches its partition there, as the id comes from the URL.
    private static final String DOCS = BASE + "/dbs/db/colls/items/docs";
    private static final String PARTITION_KEY = "[\"one\"]";
    /** One character past the longest string Jackson reads by default. */
    private static final int UNREADABLE_STRING = 100_000_001;

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"db\"}")
                .post(BASE + "/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"items\",\"partitionKey\":{\"paths\":[\"/id\"],\"kind\":\"Hash\"}}")
                .post(BASE + "/dbs/db/colls").then().statusCode(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"id\":", "", "null", "[1]", "\"text\"", "{\"id\":\"one\"} trailing"})
    void createRefusesABodyThatIsNotOneJsonObject(String body) {
        assertBadRequest(given().contentType("application/json").body(body).post(DOCS).then());
        assertBadRequest(given().contentType("application/json").header("x-ms-documentdb-is-upsert", "True")
                .body(body).post(DOCS).then());

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"value\":", "", "null", "[1]", "\"text\"", "{\"value\":2} trailing"})
    void replaceRefusesABodyThatIsNotOneJsonObjectAndKeepsTheItem(String body) {
        String etag = createItem();

        assertBadRequest(given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body(body).put(DOCS + "/one").then());

        assertItemUnchanged(etag);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"operations\":[", "[{\"op\":", "", "null", "[1]", "\"text\"",
            "{\"operations\":[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]} trailing",
            "[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}] trailing"})
    void patchRefusesABodyThatDoesNotParseAndKeepsTheItem(String body) {
        String etag = createItem();

        assertBadRequest(given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body(body).patch(DOCS + "/one").then());

        assertItemUnchanged(etag);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"operations\":null}", "{\"operations\":\"set\"}", "{\"operations\":{}}",
            "{\"operations\":[1]}", "{\"operations\":[null]}", "[[{\"op\":\"set\"}]]", "[\"set\"]"})
    void patchRefusesOperationsThatAreNotAnArrayOfObjectsAndKeepsTheItem(String body) {
        String etag = createItem();

        assertBadRequest(given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body(body).patch(DOCS + "/one").then());

        assertItemUnchanged(etag);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"operations\":[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]}",
            "[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]"})
    void patchAcceptsBothBodyFormsAfterAByteOrderMark(String body) {
        createItem();
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] json = body.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = Arrays.copyOf(bom, bom.length + json.length);
        System.arraycopy(json, 0, withBom, bom.length, json.length);

        given().contentType("application/json").header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body(withBom).patch(DOCS + "/one").then().statusCode(200).body("value", is(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"operations\":[{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]}",
            " [{\"op\":\"set\",\"path\":\"/value\",\"value\":2}]"})
    void patchStillAcceptsBothBodyForms(String body) {
        createItem();

        given().contentType("application/json").header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body(body).patch(DOCS + "/one").then().statusCode(200).body("value", is(2));
    }

    @Test
    void aStringTooLongToParseIsTooLargeRatherThanAnEmptyItem() {
        String body = "{\"id\":\"big\",\"value\":\"" + "x".repeat(UNREADABLE_STRING) + "\"}";

        given().contentType("application/json").body(body).post(DOCS)
                .then().statusCode(413).body("code", equalTo("RequestEntityTooLarge"));

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void aSmallBodyNestedTooDeepToParseIsABadRequest() {
        int depth = 5_000;
        String body = "{\"id\":\"deep\",\"value\":" + "[".repeat(depth) + "]".repeat(depth) + "}";

        assertBadRequest(given().contentType("application/json").body(body).post(DOCS).then());

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void aBodyThatFailsEarlyIsRefusedWithoutReadingTheRest() {
        // Too deeply nested at its start, then over the item limit in padding the parser never needs to read: the
        // whole body is not read, so it is not counted as too large.
        int depth = 5_000;
        String body = "{\"id\":\"deep\",\"value\":" + "[".repeat(depth) + " ".repeat(3 * 1024 * 1024)
                + "]".repeat(depth) + "}";

        assertBadRequest(given().contentType("application/json").body(body).post(DOCS).then());

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void aBodyThatFailsEarlyIsRefusedBeforeTheClientHasSentTheRest() throws IOException {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            // Announces 10 MB, sends an invalid start and waits: the refusal must not wait for the other bytes. The
            // start is longer than the 4 bytes Jackson reads to detect the encoding, and its error is one character:
            // after an invalid word such as x, Jackson would read on to the end of the word to quote it.
            out.write(("POST " + DOCS + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + 10 * 1024 * 1024 + "\r\n\r\n{\"id\":}").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();

            assertThat(statusLine, startsWith("HTTP/1.1 400"));
        }
        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    private static String createItem() {
        return given().contentType("application/json").header("x-ms-documentdb-partitionkey", PARTITION_KEY)
                .body("{\"id\":\"one\",\"value\":1}").post(DOCS)
                .then().statusCode(201).extract().path("_etag");
    }

    private static void assertItemUnchanged(String etag) {
        given().header("x-ms-documentdb-partitionkey", PARTITION_KEY).get(DOCS + "/one")
                .then().statusCode(200).body("value", is(1)).body("_etag", equalTo(etag));
    }

    private static void assertBadRequest(ValidatableResponse response) {
        // Not the partition key mismatch an empty document would be refused for.
        response.statusCode(400).body("code", equalTo("BadRequest"))
                .body("message", startsWith("The request body is not valid JSON"));
    }
}
