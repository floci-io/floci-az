package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The storage data plane's control documents are refused with {@code 413 RequestBodyTooLarge} once they are far larger
 * than any valid one, without being read into memory first.
 */
@QuarkusTest
class StorageControlBodyLimitTest {

    private static final int MIB = 1024 * 1024;
    private static final String ACCOUNT = "/bodylimitacct";
    private static final String CONTAINER = ACCOUNT + "/docs";
    private static final String BLOB = CONTAINER + "/a.txt";
    private static final String QUEUE = ACCOUNT + "-queue/jobs";

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put(CONTAINER + "?restype=container").then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("hello").put(BLOB).then().statusCode(201);
        given().put(QUEUE).then().statusCode(201);
        given().contentType("application/json").body("{\"TableName\":\"People\"}")
                .post(ACCOUNT + "-table/Tables").then().statusCode(201);
    }

    @ParameterizedTest
    @CsvSource({
        "PUT,  /bodylimitacct?restype=service&comp=properties",
        "POST, /bodylimitacct?restype=service&comp=userdelegationkey",
        "POST, /bodylimitacct?restype=service&comp=batch",
        "PUT,  /bodylimitacct/docs?restype=container&comp=acl",
        "POST, /bodylimitacct/docs?restype=container&comp=batch",
        "PUT,  /bodylimitacct/docs/a.txt?comp=tags",
        "PUT,  /bodylimitacct/docs/a.txt?comp=blocklist",
        "PUT,  /bodylimitacct-queue/jobs?comp=acl",
        "POST, /bodylimitacct-queue/jobs/messages",
        "PUT,  /bodylimitacct-queue/jobs/messages/id?popreceipt=receipt",
        "PUT,  /bodylimitacct-table/People?comp=acl",
        "POST, /bodylimitacct-table/Tables",
    })
    void aDeclaredLengthOverTheLimitIsRefusedBeforeTheBodyIsSent(String method, String target) throws IOException {
        String response = exchange(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Authorization: Bearer token\r\nContent-Type: application/xml\r\nConnection: close\r\n"
                + "Content-Length: 400000000\r\n\r\n");

        assertThat(response, startsWith("HTTP/1.1 413"));
        assertThat(response.toLowerCase(), containsString("x-ms-error-code: requestbodytoolarge"));
    }

    @ParameterizedTest
    @CsvSource({
        "PUT,  /bodylimitacct?restype=service&comp=properties,         1",
        "POST, /bodylimitacct?restype=service&comp=userdelegationkey,  1",
        "PUT,  /bodylimitacct/docs?restype=container&comp=acl,         1",
        "POST, /bodylimitacct/docs?restype=container&comp=batch,       4",
        "PUT,  /bodylimitacct/docs/a.txt?comp=tags,                    1",
        "PUT,  /bodylimitacct/docs/a.txt?comp=blocklist,               16",
        "PUT,  /bodylimitacct-queue/jobs?comp=acl,                     1",
        "POST, /bodylimitacct-queue/jobs/messages,                     1",
        "PUT,  /bodylimitacct-queue/jobs/messages/id?popreceipt=receipt, 1",
        "PUT,  /bodylimitacct-table/People?comp=acl,                   1",
        "POST, /bodylimitacct-table/Tables,                            1",
    })
    void aChunkedBodyIsRefusedOnceItPassesTheLimit(String method, String target, int limitMib) throws IOException {
        // One chunk of the limit plus one byte, and no last chunk: the refusal cannot be waiting for the end.
        int size = limitMib * MIB + 1;
        byte[] chunk = new byte[size];
        Arrays.fill(chunk, (byte) 'a');

        String response = exchange(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Authorization: Bearer token\r\nContent-Type: application/xml\r\nConnection: close\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(size) + "\r\n", chunk);

        assertThat(response, startsWith("HTTP/1.1 413"));
        assertThat(response.toLowerCase(), containsString("x-ms-error-code: requestbodytoolarge"));
    }

    @Test
    void theRefusalIsAStorageXmlErrorAndChangesNothing() {
        given().body("<Tags><TagSet><Tag><Key>env</Key><Value>dev</Value></Tag></TagSet></Tags>")
                .put(BLOB + "?comp=tags").then().statusCode(204);

        given().body(filler(MIB + 1)).put(BLOB + "?comp=tags")
                .then().statusCode(413)
                .contentType(startsWith("application/xml"))
                .header("x-ms-error-code", equalTo("RequestBodyTooLarge"))
                .body("Error.Code", equalTo("RequestBodyTooLarge"));

        given().get(BLOB + "?comp=tags").then().statusCode(200)
                .body("Tags.TagSet.Tag.Value", equalTo("dev"));
    }

    @Test
    void aBodyOfExactlyTheLimitIsStillParsed() {
        // Not XML, so it is the parser and not the limit that refuses it.
        given().body(filler(MIB)).put(CONTAINER + "?restype=container&comp=acl")
                .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidXmlDocument"));
    }

    @Test
    void theLargestValidBlockListIsNotRefusedForItsSize() {
        // 50,000 blocks with the longest ID Azure allows, 64 bytes before encoding, in the longest element, indented.
        String blockId = Base64.getEncoder().encodeToString(new byte[64]);
        given().body("x").put(BLOB + "?comp=block&blockid=" + blockId).then().statusCode(201);
        String entry = "\r\n        <Uncommitted>" + blockId + "</Uncommitted>";
        byte[] body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n<BlockList>" + entry.repeat(50_000)
                + "\r\n</BlockList>").getBytes(StandardCharsets.UTF_8);
        assertThat(body.length, greaterThan(6 * MIB - 512 * 1024));

        given().body(body).put(BLOB + "?comp=blocklist").then().statusCode(201);

        given().get(BLOB).then().statusCode(200).header("Content-Length", equalTo("50000"));
    }

    @Test
    void aBlockListOverAzuresBlockCountIsRefused() {
        given().body("x").put(BLOB + "?comp=block&blockid=AA==").then().statusCode(201);

        given().body("<BlockList>" + "<Latest>AA==</Latest>".repeat(50_001) + "</BlockList>")
                .put(BLOB + "?comp=blocklist")
                .then().statusCode(400).header("x-ms-error-code", equalTo("BlockListTooLong"));

        given().get(BLOB).then().statusCode(200).body(equalTo("hello"));
    }

    @Test
    void anOversizedCreateTableIsRefusedInTheTableServicesErrorShape() {
        given().contentType("application/json").body("{\"TableName\":\"" + "a".repeat(MIB) + "\"}")
                .post(ACCOUNT + "-table/Tables")
                .then().statusCode(413).header("x-ms-error-code", equalTo("RequestBodyTooLarge"))
                .body("'odata.error'.code", equalTo("RequestBodyTooLarge"));
    }

    /** Far more than the socket buffers hold, so the client blocks until the server takes the rest of the body. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aClientThatSendsItsWholeBodyFirstStillGetsTheRefusalAndKeepsItsConnection(boolean chunked) {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try (Socket socket = new Socket("localhost", RestAssured.port)) {
                socket.setSoTimeout(10_000);
                OutputStream out = socket.getOutputStream();
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.US_ASCII));
                byte[] body = filler(64 * MIB);
                String framing = chunked ? "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(body.length) + "\r\n"
                        : "Content-Length: " + body.length + "\r\n\r\n";
                String end = chunked ? "\r\n0\r\n\r\n" : "";
                out.write(("PUT " + BLOB + "?comp=blocklist HTTP/1.1\r\nHost: localhost\r\n" + framing)
                        .getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.write(end.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String refusal = readHead(in);
                assertThat(refusal, startsWith("HTTP/1.1 413"));
                // The error XML is ASCII, so a character is a byte.
                for (int left = contentLength(refusal); left > 0; left--) {
                    assertThat(in.read(), greaterThan(-1));
                }

                out.write(("HEAD " + BLOB + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                assertThat(readHead(in), startsWith("HTTP/1.1 200"));
            }
        });
    }

    /** The second target answers 404 for its missing queue before it gets to the body. */
    @ParameterizedTest
    @CsvSource({
        "PUT,  /bodylimitacct/docs/a.txt?comp=blocklist, 413",
        "POST, /bodylimitacct-queue/missing/messages,    404",
    })
    void theRestOfARefusedUploadIsNotKeptInMemory(String method, String target, int status) {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            try (Socket socket = new Socket("localhost", RestAssured.port)) {
                socket.setSoTimeout(10_000);
                OutputStream out = socket.getOutputStream();
                byte[] block = filler(MIB);
                long before = usedHeap();
                out.write((method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400000000\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                for (int sent = 0; sent < 256; sent++) {
                    out.write(block);
                }

                assertThat(readHead(new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.US_ASCII))), startsWith("HTTP/1.1 " + status));
                assertThat(usedHeap() - before, lessThan(128L * MIB));
            }
        });
    }

    private static long usedHeap() {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        memory.gc();
        return memory.getHeapMemoryUsage().getUsed();
    }

    @Test
    void theLargestValidQueueMessageIsNotRefusedForItsSize() {
        // 64 KiB of text in the longest escape XML has for a character a message can hold.
        given().body("<QueueMessage><MessageText>" + "&quot;".repeat(64 * 1024) + "</MessageText></QueueMessage>")
                .post(QUEUE + "/messages").then().statusCode(201);

        given().get(QUEUE + "/messages?peekonly=true").then().statusCode(200)
                .body("QueueMessagesList.QueueMessage.MessageText", equalTo("\"".repeat(64 * 1024)));
    }

    @Test
    void blobDataIsNotLimited() {
        given().header("x-ms-blob-type", "BlockBlob").body(filler(17 * MIB)).put(CONTAINER + "/big.bin")
                .then().statusCode(201);
    }

    private static byte[] filler(int size) {
        byte[] body = new byte[size];
        Arrays.fill(body, (byte) 'a');
        return body;
    }

    /** Sends the bytes and returns the response's status line and headers, leaving the request unfinished. */
    private static String exchange(String head, byte... body) throws IOException {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();

            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII));
            return readHead(in);
        }
    }

    private static String readHead(BufferedReader in) throws IOException {
        StringBuilder response = new StringBuilder();
        String line = in.readLine();
        while (line != null && !line.isEmpty()) {
            response.append(line).append('\n');
            line = in.readLine();
        }
        return response.toString();
    }

    private static int contentLength(String head) {
        return head.lines().filter(line -> line.toLowerCase().startsWith("content-length:"))
                .mapToInt(line -> Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()))
                .findFirst().orElseThrow();
    }
}
