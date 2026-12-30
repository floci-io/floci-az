package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * The storage data plane's size-limited bodies are refused at the size, and with the answer, that Azure gave in a live
 * probe on 2026-12-27, without being read into memory first. The sizes are spelled out here rather than taken from
 * {@code StorageControlBody}, so that a changed constant fails. Azure's limit for Update Message was not probed: it
 * shares Put Message's.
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
        "PUT,  /bodylimitacct?restype=service&comp=properties,           413, RequestBodyTooLarge",
        "POST, /bodylimitacct?restype=service&comp=userdelegationkey,    413, RequestBodyTooLarge",
        "POST, /bodylimitacct?restype=service&comp=batch,                202, RequestBodyTooLarge",
        "PUT,  /bodylimitacct/docs?restype=container&comp=acl,           413, RequestBodyTooLarge",
        "POST, /bodylimitacct/docs?restype=container&comp=batch,         202, RequestBodyTooLarge",
        "PUT,  /bodylimitacct/docs/a.txt?comp=tags,                      400, TagsTooLarge",
        "PUT,  /bodylimitacct/docs/a.txt?comp=blocklist,                 413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-queue/jobs?comp=acl,                       413, RequestBodyTooLarge",
        "POST, /bodylimitacct-queue/jobs/messages,                       413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-queue/jobs/messages/id?popreceipt=receipt, 413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-table/People?comp=acl,                     413, RequestBodyTooLarge",
        "POST, /bodylimitacct-table/Tables,                              413, RequestBodyTooLarge",
        "POST, /bodylimitacct-table/People,                              413, RequestBodyTooLarge",
    })
    void aDeclaredLengthOverTheLimitIsRefusedBeforeTheBodyIsSent(String method, String target, int status,
                                                                 String errorCode) throws IOException {
        String response = exchange(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Authorization: Bearer token\r\nContent-Type: application/xml\r\nConnection: close\r\n"
                + "Content-Length: 400000000\r\n\r\n");

        assertRefused(response, status, errorCode);
    }

    @ParameterizedTest
    @CsvSource({
        "PUT,  /bodylimitacct?restype=service&comp=properties,           51200,    413, RequestBodyTooLarge",
        "POST, /bodylimitacct?restype=service&comp=userdelegationkey,    300,      413, RequestBodyTooLarge",
        "POST, /bodylimitacct?restype=service&comp=batch,                4194304,  202, RequestBodyTooLarge",
        "PUT,  /bodylimitacct/docs?restype=container&comp=acl,           10000,    413, RequestBodyTooLarge",
        "POST, /bodylimitacct/docs?restype=container&comp=batch,         4194304,  202, RequestBodyTooLarge",
        "PUT,  /bodylimitacct/docs/a.txt?comp=tags,                      10240,    400, TagsTooLarge",
        "PUT,  /bodylimitacct/docs/a.txt?comp=blocklist,                 12800000, 413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-queue/jobs?comp=acl,                       10000,    413, RequestBodyTooLarge",
        "POST, /bodylimitacct-queue/jobs/messages,                       131584,   413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-queue/jobs/messages/id?popreceipt=receipt, 131584,   413, RequestBodyTooLarge",
        "PUT,  /bodylimitacct-table/People?comp=acl,                     10000,    413, RequestBodyTooLarge",
        "POST, /bodylimitacct-table/Tables,                              4194304,  413, RequestBodyTooLarge",
        "POST, /bodylimitacct-table/People,                              4194304,  413, RequestBodyTooLarge",
    })
    void aChunkedBodyIsRefusedOnceItPassesTheLimit(String method, String target, int limit, int status,
                                                   String errorCode) throws IOException {
        // One chunk of the limit plus one byte, and no last chunk: the refusal cannot be waiting for the end.
        int size = limit + 1;

        String response = exchange(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Authorization: Bearer token\r\nContent-Type: application/xml\r\nConnection: close\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(size) + "\r\n", filler(size));

        assertRefused(response, status, errorCode);
    }

    /** In a batch the refusal is a part of the body, with the same header line as a refusal of its own. */
    private static void assertRefused(String response, int status, String errorCode) {
        assertThat(response, startsWith("HTTP/1.1 " + status));
        assertThat(response.toLowerCase(), containsString("x-ms-error-code: " + errorCode.toLowerCase()));
    }

    static Stream<Arguments> validDocuments() {
        String xml = "application/xml";
        String json = "application/json";
        String acl = "<SignedIdentifiers/>";
        // The longest timestamps an SDK sends, with seven fractional digits.
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String keyInfo = "<?xml version=\"1.0\" encoding=\"utf-8\"?><KeyInfo><Start>" + sevenDigits(now)
                + "</Start><Expiry>" + sevenDigits(now.plus(1, ChronoUnit.HOURS)) + "</Expiry></KeyInfo>";
        return Stream.of(
                arguments("PUT", ACCOUNT + "?restype=service&comp=properties", xml, "<StorageServiceProperties/>",
                        51_200, 202, 413),
                arguments("POST", ACCOUNT + "?restype=service&comp=userdelegationkey", xml, keyInfo, 300, 200, 413),
                arguments("PUT", CONTAINER + "?restype=container&comp=acl", xml, acl, 10_000, 200, 413),
                arguments("PUT", BLOB + "?comp=tags", xml, "<Tags><TagSet/></Tags>", 10_240, 204, 400),
                arguments("PUT", BLOB + "?comp=blocklist", xml, "<BlockList><Latest>AA==</Latest></BlockList>",
                        12_800_000, 201, 413),
                arguments("PUT", QUEUE + "?comp=acl", xml, acl, 10_000, 204, 413),
                arguments("POST", QUEUE + "/messages", xml,
                        "<QueueMessage><MessageText>hi</MessageText></QueueMessage>", 131_584, 201, 413),
                arguments("PUT", ACCOUNT + "-table/People?comp=acl", xml, acl, 10_000, 204, 413),
                arguments("POST", ACCOUNT + "-table/Tables", json, "{\"TableName\":\"Padded\"}", 4_194_304, 201, 413),
                arguments("POST", ACCOUNT + "-table/People", json, "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}",
                        4_194_304, 201, 413));
    }

    private static String sevenDigits(Instant instant) {
        return instant.toString().replace("Z", ".0000000Z");
    }

    @ParameterizedTest(name = "{0} {1}: {4} bytes")
    @MethodSource("validDocuments")
    void aValidDocumentPaddedToTheLimitIsAcceptedAndOneByteMoreIsRefused(
            String method, String target, String contentType, String document, int limit, int accepted, int refused) {
        given().body("x").put(BLOB + "?comp=block&blockid=AA==").then().statusCode(201);

        given().header("Authorization", "Bearer token").contentType(contentType).body(padded(document, limit + 1))
                .request(method, target).then().statusCode(refused);

        given().header("Authorization", "Bearer token").contentType(contentType).body(padded(document, limit))
                .request(method, target).then().statusCode(accepted);
    }

    @Test
    void aBatchPaddedToTheLimitRunsAndOneByteMoreIsRefusedInItsOnlyPart() {
        String batch = "--b\r\nContent-Type: application/http\r\nContent-Transfer-Encoding: binary\r\n"
                + "Content-ID: 1\r\n\r\nDELETE " + BLOB + " HTTP/1.1\r\n\r\n--b--\r\n";
        String target = CONTAINER + "?restype=container&comp=batch";

        String refusal = given().header("Content-Type", "multipart/mixed; boundary=b")
                .header("x-ms-version", "2021-12-02").body(padded(batch, 4 * MIB + 1))
                .post(target).then().statusCode(202)
                .contentType(startsWith("multipart/mixed; boundary=batchresponse_"))
                .extract().asString();
        assertThat(refusal.split("HTTP/1\\.1 ", -1).length, equalTo(2));
        assertThat(refusal, containsString("Content-Type: application/http\r\n\r\nHTTP/1.1 413 "));
        assertThat(refusal, containsString("x-ms-error-code: RequestBodyTooLarge"));
        assertThat(refusal, containsString("<Code>RequestBodyTooLarge</Code>"));
        assertThat(refusal, containsString("x-ms-version: 2021-12-02"));
        assertThat(refusal, not(containsString("Content-ID:")));
        given().get(BLOB).then().statusCode(200);

        String accepted = given().header("Content-Type", "multipart/mixed; boundary=b").body(padded(batch, 4 * MIB))
                .post(target).then().statusCode(202).extract().asString();
        assertThat(accepted, containsString("HTTP/1.1 202 Accepted"));
        given().get(BLOB).then().statusCode(404);
    }

    @Test
    void theRefusalIsAStorageXmlErrorAndChangesNothing() {
        String acl = CONTAINER + "?restype=container&comp=acl";
        given().body("<SignedIdentifiers><SignedIdentifier><Id>reader</Id><AccessPolicy>"
                        + "<Expiry>2030-01-01T00:00:00Z</Expiry><Permission>r</Permission></AccessPolicy>"
                        + "</SignedIdentifier></SignedIdentifiers>")
                .put(acl).then().statusCode(200);

        given().body(padded("<SignedIdentifiers/>", 10_001)).put(acl)
                .then().statusCode(413)
                .contentType(startsWith("application/xml"))
                .header("x-ms-error-code", equalTo("RequestBodyTooLarge"))
                .body("Error.Code", equalTo("RequestBodyTooLarge"));

        given().get(acl).then().statusCode(200)
                .body("SignedIdentifiers.SignedIdentifier.Id", equalTo("reader"));
    }

    @Test
    void oversizedTagsAreRefusedAsTooLargeTagsAndChangeNothing() {
        given().body("<Tags><TagSet><Tag><Key>env</Key><Value>dev</Value></Tag></TagSet></Tags>")
                .put(BLOB + "?comp=tags").then().statusCode(204);

        given().body(padded("<Tags><TagSet/></Tags>", 10_241)).put(BLOB + "?comp=tags")
                .then().statusCode(400)
                .contentType(startsWith("application/xml"))
                .header("x-ms-error-code", equalTo("TagsTooLarge"))
                .body("Error.Code", equalTo("TagsTooLarge"))
                .body("Error.Message", equalTo("The tags specified exceed the maximum permissible limit."));

        given().get(BLOB + "?comp=tags").then().statusCode(200)
                .body("Tags.TagSet.Tag.Value", equalTo("dev"));
    }

    @Test
    void theLargestValidTagSetIsNotRefusedForItsSize() {
        StringBuilder body = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><Tags><TagSet>");
        for (int tag = 0; tag < 10; tag++) {
            body.append("<Tag><Key>").append(tag).append("k".repeat(127)).append("</Key><Value>")
                    .append("v".repeat(256)).append("</Value></Tag>");
        }

        given().body(body.append("</TagSet></Tags>").toString()).put(BLOB + "?comp=tags").then().statusCode(204);

        given().get(BLOB + "?comp=tags").then().statusCode(200)
                .body("Tags.TagSet.Tag.size()", equalTo(10));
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
                .then().statusCode(400).header("x-ms-error-code", equalTo("BlockListTooLong"))
                .body("Error.Message", equalTo("The block list may not contain more than 50,000 blocks."));

        given().get(BLOB).then().statusCode(200).body(equalTo("hello"));
    }

    @Test
    void anOversizedCreateTableIsRefusedInTheTableServicesErrorShape() {
        given().contentType("application/json").body("{\"TableName\":\"" + "a".repeat(4 * MIB) + "\"}")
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
    void aMessageOf64KibFitsUnlessEscapingGrowsItPastTheLimit() {
        String text = "a".repeat(64 * 1024);
        given().body("<QueueMessage><MessageText>" + text + "</MessageText></QueueMessage>")
                .post(QUEUE + "/messages").then().statusCode(201);

        // The same number of characters, each six bytes on the wire: Azure's limit counts those.
        given().body("<QueueMessage><MessageText>" + "&quot;".repeat(64 * 1024) + "</MessageText></QueueMessage>")
                .post(QUEUE + "/messages")
                .then().statusCode(413).header("x-ms-error-code", equalTo("RequestBodyTooLarge"));

        given().get(QUEUE + "/messages?peekonly=true&numofmessages=32").then().statusCode(200)
                .body("QueueMessagesList.QueueMessage.MessageText", equalTo(text));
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

    /** The ASCII document followed by spaces, up to the size. */
    private static byte[] padded(String document, int size) {
        byte[] body = Arrays.copyOf(document.getBytes(StandardCharsets.US_ASCII), size);
        Arrays.fill(body, document.length(), size, (byte) ' ');
        return body;
    }

    /** Sends the bytes and returns the whole response, leaving the request unfinished. */
    private static String exchange(String head, byte... body) throws IOException {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();

            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII));
            String responseHead = readHead(in);
            StringBuilder response = new StringBuilder(responseHead).append('\n');
            // The bodies are ASCII, so a character is a byte.
            for (int left = contentLength(responseHead); left > 0; left--) {
                int next = in.read();
                assertThat(next, greaterThan(-1));
                response.append((char) next);
            }
            return response.toString();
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
