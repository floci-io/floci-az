package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
public class QueueServiceTest {

    private static final String ACCOUNT = "devstoreaccount1-queue";
    private static final String QUEUE = "test-queue";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void getQueueServicePropertiesReturnsXml() {
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType("application/xml")
            .body(startsWith("<StorageServiceProperties>"))
            .body("StorageServiceProperties.Logging.Version", equalTo("1.0"))
            .body(containsString("<Logging>"))
            .body(not(containsString("XmlBuilder@")));
    }

    @Test
    void setQueueServicePropertiesReturns202() {
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties><Logging><Version>1.0</Version></Logging></StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(202);
    }

    @Test
    void postQueueServicePropertiesIsNotImplemented() {
        given()
            .when().post("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(501);
    }

    // Live probe 2026-12-15: a request at the service that names no Queue operation is a 400 naming comp.
    @Test
    void aServiceRequestWithNoCompIsAnInvalidQueryParameter() {
        for (String method : List.of("GET", "PUT", "DELETE", "PATCH")) {
            expectInvalidComp(given().when().request(method, "/{account}", ACCOUNT), "");
        }
        expectInvalidComp(given().when().get("/{account}?restype=foo", ACCOUNT), "");
        expectInvalidComp(given().when().get("/{account}?restype=service", ACCOUNT), "");
        expectInvalidComp(given().when().get("/{account}?comp=properties", ACCOUNT), "properties");
    }

    // Live probe 2026-12-15: a queue takes only PUT and DELETE without a comp, and the Allow header still lists GET.
    @Test
    void aQueueWithNoCompRefusesEveryVerbButPutAndDelete() {
        given().when().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        for (String method : List.of("GET", "PATCH", "POST")) {
            given().when().request(method, "/{account}/{queue}", ACCOUNT, QUEUE)
                .then()
                .statusCode(405)
                .header("x-ms-error-code", "UnsupportedHttpVerb")
                .header("Allow", "GET,HEAD,PUT,DELETE")
                .body(containsString("<Code>UnsupportedHttpVerb</Code>"));
        }
        given().when().get("/{account}/{queue}?restype=foo", ACCOUNT, QUEUE)
            .then().statusCode(405).header("Allow", "GET,HEAD,PUT,DELETE");
        given().when().head("/{account}/{queue}", ACCOUNT, QUEUE)
            .then()
            .statusCode(405)
            .header("x-ms-error-code", "UnsupportedHttpVerb")
            .header("Allow", "GET,HEAD,PUT,DELETE")
            .header("Content-Type", nullValue());
    }

    // Learn's Get Queue Metadata page lists HEAD as well as GET.
    @Test
    void headWithCompMetadataReturnsTheQueueMetadata() {
        given().header("x-ms-meta-owner", "sdk").when().put("/{account}/{queue}", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given().when().head("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", "sdk")
            .header("x-ms-approximate-messages-count", "0");
    }

    // Live probe 2026-12-15: GET on one message is a 405 that allows only DELETE, whatever follows the id.
    @Test
    void getOnOneMessageIsAnUnsupportedVerb() {
        given().when().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);
        given().contentType("application/xml").body("<QueueMessage><MessageText>m</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE).then().statusCode(201);

        for (String path : List.of("/{account}/{queue}/messages/abc", "/{account}/{queue}/messages/abc/extra")) {
            given().when().get(path, ACCOUNT, QUEUE)
                .then()
                .statusCode(405)
                .header("x-ms-error-code", "UnsupportedHttpVerb")
                .header("Allow", "DELETE");
        }
        given().when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then().statusCode(200).body(containsString("<MessageText>m</MessageText>"));
    }

    @Test
    void patchOnTheMessagesIsAnUnsupportedVerb() {
        given().when().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        given().when().patch("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(405)
            .header("x-ms-error-code", "UnsupportedHttpVerb")
            .header("Allow", nullValue());
    }

    // An empty segment after the queue is a path under it, not the queue itself.
    @Test
    void anEmptySegmentUnderAQueueIsAnInvalidUriAndCreatesNothing() {
        given().when().put("/{account}/{queue}//x", ACCOUNT, QUEUE)
            .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        given().when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE).then().statusCode(404);
    }

    // Live probe 2026-12-15: a path under a queue other than /messages does not exist.
    @Test
    void aPathUnderAQueueOtherThanMessagesIsAnInvalidUri() {
        given().when().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        for (String method : List.of("GET", "POST")) {
            given().when().request(method, "/{account}/{queue}/foo", ACCOUNT, QUEUE)
                .then()
                .statusCode(400)
                .header("x-ms-error-code", "InvalidUri")
                .body(containsString("<UriPath>/" + QUEUE + "/foo</UriPath>"));
        }
    }

    private static void expectInvalidComp(Response response, String value) {
        response.then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidQueryParameterValue")
            .body(containsString("<QueryParameterName>comp</QueryParameterName>"))
            .body(containsString("<QueryParameterValue>" + value + "</QueryParameterValue>"));
    }

    @Test
    void messagesComeBackInSendOrder() {
        given().when().put("/{account}/fifo-queue", ACCOUNT).then().statusCode(201);
        for (int i = 0; i < 8; i++) {
            given().contentType("application/xml")
                .body("<QueueMessage><MessageText>m" + i + "</MessageText></QueueMessage>")
                .when().post("/{account}/fifo-queue/messages", ACCOUNT)
                .then().statusCode(201);
        }

        given().when().get("/{account}/fifo-queue/messages?peekonly=true&numofmessages=8", ACCOUNT)
            .then().statusCode(200)
            .body("QueueMessagesList.QueueMessage.MessageText",
                contains("m0", "m1", "m2", "m3", "m4", "m5", "m6", "m7"));

        given().when().delete("/{account}/fifo-queue", ACCOUNT).then().statusCode(204);
    }

    @Test
    void createAndDeleteQueue() {
        given()
            .when().put("/{account}/{queue}", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().delete("/{account}/{queue}", ACCOUNT, QUEUE)
            .then().statusCode(204);
    }

    @Test
    void createExistingQueuePreservesMetadata() {
        given()
            .header("x-ms-meta-owner", "sdk")
            .put("/{account}/{queue}", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .put("/{account}/{queue}", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", equalTo("sdk"));
    }

    @Test
    void putAndGetMessage() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>hello</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(containsString("hello"));
    }

    @Test
    void pathStyleQueueMessageAndMessageIdRoutesReachQueue() {
        String account = "pathstylequeueaccount";
        String queue = "pathstyle-orders";

        given()
            .queryParam("restype", "queue")
            .when().put("/{account}/{queue}", account, queue)
            .then().statusCode(201);

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>path-style-message</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", account, queue)
            .then().statusCode(201);

        Response messages = given()
            .when().get("/{account}/{queue}/messages", account, queue);
        messages.then().statusCode(200).body(containsString("path-style-message"));
        String messageId = messages.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = messages.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}",
                account, queue, messageId, popReceipt)
            .then().statusCode(204);
    }

    @Test
    void getFromEmptyQueueReturnsEmptyList() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("<QueueMessage>")));
    }

    @Test
    void getMissingQueueReturns404() {
        given()
            .when().get("/{account}/no-such-queue/messages", ACCOUNT)
            .then().statusCode(404);
    }

    @Test
    void deleteMessage() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>to-delete</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        Response dequeue = given()
            .get("/{account}/{queue}/messages", ACCOUNT, QUEUE);
        String messageId = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("to-delete")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "not xml",
            "{\"MessageText\":\"json\"}",
            "<QueueMessage><MessageText>unclosed",
            "<QueueMessage><MessageText>&#x1;</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a&undeclared;b</MessageText></QueueMessage>",
            "<QueueMessage/>",
            "<QueueMessage></QueueMessage>",
            "<QueueMessage><MessageText>a</MessageText></QueueMessage>junk",
            "<Other><MessageText>a</MessageText></Other>",
            "<QueueMessage xmlns=\"urn:x\"><MessageText>a</MessageText></QueueMessage>",
            "<x:QueueMessage xmlns:x=\"urn:x\"><MessageText>a</MessageText></x:QueueMessage>",
            "<queuemessage><MessageText>a</MessageText></queuemessage>",
            "<QueueMessage><messagetext>a</messagetext></QueueMessage>",
            "<QueueMessage><Other>x</Other></QueueMessage>",
            "\n<?xml version=\"1.0\" encoding=\"utf-8\"?><QueueMessage><MessageText>a</MessageText></QueueMessage>"
    })
    void putMessageWithAMalformedBodyOrNoMessageTextIsRejectedAndStoresNothing(String body) {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .contentType("application/xml")
            .body(body)
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument")
            .body("Error.Code", equalTo("InvalidXmlDocument"))
            .body("Error.Message", startsWith("XML specified is not syntactically valid."));

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .header("x-ms-approximate-messages-count", "0");
    }

    @Test
    void putMessageWithAnEmptyMessageTextIsAccepted() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText></MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<QueueMessage>\n  %s\n</QueueMessage>\n",
            "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><QueueMessage>%s</QueueMessage>",
            "<QueueMessage xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"><!-- c -->%s</QueueMessage>"
    })
    void putMessageKeepsTheTextOfAWellFormedDocument(String document) {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        String body = document.formatted("<MessageText> &lt;b&gt;h\u00e9llo&lt;/b&gt; &amp; <![CDATA[<c/>]]></MessageText>");

        given()
            .contentType("application/xml")
            .body(body.getBytes(StandardCharsets.UTF_8))
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        String text = given().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .xmlPath().getString("QueueMessagesList.QueueMessage.MessageText");
        assertEquals("<b>h\u00e9llo</b> & <c/>", text.strip());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<QueueMessage><MessageText>a<b>1</b>c</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a<b><i>1</i></b>c</MessageText></QueueMessage>",
            "<QueueMessage><Other>x</Other><MessageText>a1c</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a1c</MessageText><Other><b>x</b></Other></QueueMessage>",
            "<QueueMessage>stray<MessageText>a1c</MessageText>stray</QueueMessage>",
            "<QueueMessage a=\"x\"><MessageText b=\"y\">a1c</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a1c</MessageText><MessageText>second</MessageText></QueueMessage>",
            "\n<QueueMessage><MessageText>a1c</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a1c</MessageText></QueueMessage>\n"
    })
    void putAndUpdateMessageIgnoreWhateverSurroundsTheFirstMessageText(String body) {
        Response received = putAndReceive("before-update");
        String messageId = received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .contentType("application/xml")
            .body(body)
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);
        given()
            .contentType("application/xml")
            .body(body)
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}/messages?numofmessages=2", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("QueueMessagesList.QueueMessage.size()", equalTo(2))
            .body("QueueMessagesList.QueueMessage[0].MessageText", equalTo("a1c"))
            .body("QueueMessagesList.QueueMessage[1].MessageText", equalTo("a1c"));
    }

    @Test
    void anEmptyFirstMessageTextWinsOverALaterOne() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText/><MessageText>second</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("QueueMessagesList.QueueMessage.MessageText", equalTo(""));
    }

    @Test
    void anUpdateMessageBodyMayHave131584BytesAndNoMore() {
        Response received = putAndReceive("before-update");
        String messageId = received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");
        String document = "<QueueMessage><MessageText>a</MessageText></QueueMessage>";
        String largest = document + " ".repeat(131_584 - document.length());

        given().contentType("application/xml").body(largest + " ")
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(413).header("x-ms-error-code", "RequestBodyTooLarge");
        given().contentType("application/xml").body(largest)
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);
    }

    @Test
    void putMessageReadsTheBodyInItsDeclaredEncodingAndRefusesInvalidBytes() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        String body = "<?xml version=\"1.0\" encoding=\"%s\"?>"
            + "<QueueMessage><MessageText>h\u00e9llo</MessageText></QueueMessage>";

        given()
            .contentType("application/xml")
            .body(body.formatted("utf-8").getBytes(StandardCharsets.ISO_8859_1))
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(400).header("x-ms-error-code", "InvalidXmlDocument");
        given()
            .contentType("application/xml")
            .body(body.formatted("iso-8859-1").getBytes(StandardCharsets.ISO_8859_1))
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}/messages?numofmessages=2", ACCOUNT, QUEUE)
            .then().statusCode(200)
            .body("QueueMessagesList.QueueMessage.size()", equalTo(1))
            .body("QueueMessagesList.QueueMessage.MessageText", equalTo("h\u00e9llo"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not xml",
            "<QueueMessage><MessageText>unclosed",
            "<QueueMessage><MessageText>&#x1;</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a&undeclared;b</MessageText></QueueMessage>",
            "<QueueMessage><MessageText>a</MessageText></QueueMessage>junk",
            "<Other><MessageText>a</MessageText></Other>",
            " ",
            "\n",
            "<QueueMessage/>",
            "<QueueMessage>text</QueueMessage>",
            "<QueueMessage xmlns=\"urn:x\"><MessageText>a</MessageText></QueueMessage>",
            "<x:QueueMessage xmlns:x=\"urn:x\"><MessageText>a</MessageText></x:QueueMessage>",
            "<queuemessage><MessageText>a</MessageText></queuemessage>",
            "<QueueMessage><messagetext>a</messagetext></QueueMessage>",
            "<QueueMessage><Other>x</Other></QueueMessage>"
    })
    void updateMessageWithAMalformedBodyIsRejectedAndLeavesTheMessageAlone(String body) {
        Response received = putAndReceive("keep-me");
        String messageId = received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .contentType("application/xml")
            .body(body)
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument")
            .body("Error.Code", equalTo("InvalidXmlDocument"));

        // The receipt still matches, so the rejected update did not rotate it.
        given()
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);
        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("QueueMessagesList.QueueMessage.MessageText", equalTo("keep-me"));
    }

    private static Response putAndReceive(String text) {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>" + text + "</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);
        return given().get("/{account}/{queue}/messages", ACCOUNT, QUEUE);
    }

    @Test
    void updateMessageWithAnEmptyMessageTextEmptiesTheMessage() {
        Response received = putAndReceive("before-update");
        String messageId = received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText></MessageText></QueueMessage>")
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("QueueMessagesList.QueueMessage.MessageText", equalTo(""));
    }

    @Test
    void updateMessageRefusesWhitespaceBeforeTheXmlDeclaration() {
        Response received = putAndReceive("before-update");
        String messageId = received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given()
            .contentType("application/xml")
            .body("\n<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<QueueMessage><MessageText>after-update</MessageText></QueueMessage>")
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                ACCOUNT, QUEUE, messageId, popReceipt)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument")
            .body("Error.Message", startsWith("XML specified is not syntactically valid."));
    }

    @Test
    void deleteMessageWithWrongPopReceiptReturns400() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>receipt-check</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        String messageId = given()
            .get("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt=wrong", ACCOUNT, QUEUE, messageId)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", equalTo("PopReceiptMismatch"));
    }

    @Test
    void peekOnlyDoesNotHideMessage() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>peek-me</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then().statusCode(200).body(containsString("peek-me"));

        // Message should still be visible after peek
        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then().statusCode(200).body(containsString("peek-me"));
    }

    @Test
    void numOfMessagesValidation() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}/{queue}/messages?numofmessages=0", ACCOUNT, QUEUE)
            .then().statusCode(400);

        given()
            .when().get("/{account}/{queue}/messages?numofmessages=33", ACCOUNT, QUEUE)
            .then().statusCode(400);
    }

    @Test
    void clearMessages() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>msg1</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>msg2</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        given()
            .when().delete("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}/messages?numofmessages=32", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("<QueueMessage>")));
    }

    @Test
    void setAndGetQueueMetadata() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .header("x-ms-meta-owner", "sdk")
            .header("x-ms-meta-purpose", "compat")
            .when().put("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", equalTo("sdk"))
            .header("x-ms-meta-purpose", equalTo("compat"))
            .header("x-ms-approximate-messages-count", equalTo("0"));
    }

    @Test
    void listQueuesIncludesMetadataWhenRequested() {
        given()
            .header("x-ms-meta-owner", "sdk")
            .put("/{account}/{queue}", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}?comp=list&include=metadata", ACCOUNT)
            .then()
            .statusCode(200)
            .body(containsString("test-queue"))
            .body(containsString("owner"))
            .body(containsString("sdk"));
    }

    @Test
    void updateMessageChangesTextAndPopReceipt() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>before</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        Response dequeue = given()
            .get("/{account}/{queue}/messages", ACCOUNT, QUEUE);
        String messageId = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        String newReceipt = given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>after</MessageText></QueueMessage>")
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then()
            .statusCode(204)
            .header("x-ms-popreceipt", not(isEmptyOrNullString()))
            .extract().header("x-ms-popreceipt");

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(400);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(containsString("after"))
            .body(not(containsString("before")));

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, newReceipt)
            .then().statusCode(204);
    }

    @Test
    void updateMessageWithoutBodyKeepsTextAndMovesVisibility() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>keep-me</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        Response dequeue = given()
            .get("/{account}/{queue}/messages?visibilitytimeout=30", ACCOUNT, QUEUE);
        String messageId = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        // A visibility-only update (no body), as SDKs send to extend a lease. The new deadline
        // must be the requested 60 s, past the 30 s the dequeue set.
        Response update = given()
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=60",
                    ACCOUNT, QUEUE, messageId, popReceipt)
            .then()
            .statusCode(204)
            .header("x-ms-popreceipt", not(isEmptyOrNullString()))
            .extract().response();
        String extended = update.header("x-ms-popreceipt");
        Instant nextVisible = ZonedDateTime.parse(update.header("x-ms-time-next-visible"),
                DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        assertTrue(nextVisible.isAfter(Instant.now().plusSeconds(45)),
                "visibility not extended to ~60 s: next visible " + nextVisible);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("keep-me")));

        String visible = given()
            .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=0",
                    ACCOUNT, QUEUE, messageId, extended)
            .then()
            .statusCode(204)
            .extract().header("x-ms-popreceipt");

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(containsString("keep-me"));

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, extended)
            .then().statusCode(400);

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, visible)
            .then().statusCode(204);
    }

    @Test
    void messageTtlExpiresMessages() throws Exception {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>short-lived</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages?messagettl=1", ACCOUNT, QUEUE);

        Thread.sleep(1200);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("short-lived")));
    }

    @Test
    void enqueueVisibilityTimeoutHidesMessageInitially() throws Exception {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>delayed</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages?visibilitytimeout=1&messagettl=5", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("delayed")));

        Thread.sleep(1200);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(containsString("delayed"));
    }

    @Test
    void approximateMessageCountIncludesHiddenAndVisibleMessages() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>parked</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages?visibilitytimeout=600", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then().statusCode(200).body(not(containsString("parked")));

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-approximate-messages-count", equalTo("1"));

        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>ready</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-approximate-messages-count", equalTo("2"));
    }

    @Test
    void approximateMessageCountIncludesMessageHiddenByReceive() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>in-flight</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        given()
            .when().get("/{account}/{queue}/messages?visibilitytimeout=600", ACCOUNT, QUEUE)
            .then().statusCode(200).body(containsString("in-flight"));

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-approximate-messages-count", equalTo("1"));
    }

    @Test
    void approximateMessageCountLeavesOutDeletedMessage() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>first</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>second</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages", ACCOUNT, QUEUE);

        Response dequeue = given()
            .get("/{account}/{queue}/messages?numofmessages=2&visibilitytimeout=600", ACCOUNT, QUEUE);
        String messageId = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage[0].MessageId");
        String popReceipt = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage[0].PopReceipt");

        given()
            .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}", ACCOUNT, QUEUE, messageId, popReceipt)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-approximate-messages-count", equalTo("1"));
    }

    @Test
    void approximateMessageCountLeavesOutExpiredMessage() throws Exception {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>short-lived</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages?messagettl=1", ACCOUNT, QUEUE);

        Thread.sleep(1200);

        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-approximate-messages-count", equalTo("0"));
    }

    // Azure hides a received message from other clients for its visibility timeout, so receives that
    // arrive at the same time get disjoint messages: none twice, none lost.
    @Test
    void concurrentReceivesReturnEachMessageToOneConsumerOnly() throws Exception {
        int consumers = 8;
        int messages = 64;
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        ExecutorService pool = Executors.newFixedThreadPool(consumers);
        try {
            for (int round = 0; round < 10; round++) {
                sendAll(pool, "round" + round + "-", messages);
                List<Callable<List<String>>> receives = new ArrayList<>();
                for (int consumer = 0; consumer < consumers; consumer++) {
                    receives.add(() -> given()
                        .when().get("/{account}/{queue}/messages?numofmessages=16&visibilitytimeout=600", ACCOUNT, QUEUE)
                        .then().statusCode(200)
                        .extract().xmlPath().getList("QueueMessagesList.QueueMessage.MessageId", String.class));
                }

                List<String> received = new ArrayList<>();
                runAtOnce(pool, receives).forEach(received::addAll);
                int distinct = new HashSet<>(received).size();
                assertEquals(distinct, received.size(),
                    "round " + round + ": " + (received.size() - distinct) + " messages returned more than once");
                assertEquals(messages, distinct, "round " + round + ": distinct messages received");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // A pop receipt stops matching once the message is updated, so of several updates sent at the same
    // time with one receipt, exactly one succeeds.
    @Test
    void concurrentUpdatesWithOnePopReceiptLetExactlyOneSucceed() throws Exception {
        int updaters = 8;
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        ExecutorService pool = Executors.newFixedThreadPool(updaters);
        try {
            for (int round = 0; round < 10; round++) {
                sendMessage("lease-" + round);
                Response dequeue = given()
                    .get("/{account}/{queue}/messages?visibilitytimeout=600", ACCOUNT, QUEUE);
                String messageId = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
                String popReceipt = dequeue.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

                List<Callable<Integer>> updates = new ArrayList<>();
                for (int updater = 0; updater < updaters; updater++) {
                    updates.add(() -> given()
                        .when().put("/{account}/{queue}/messages/{id}?popreceipt={receipt}&visibilitytimeout=600",
                            ACCOUNT, QUEUE, messageId, popReceipt)
                        .statusCode());
                }

                List<Integer> statuses = runAtOnce(pool, updates);
                assertEquals(1, Collections.frequency(statuses, 204), "round " + round + " statuses " + statuses);
                assertEquals(updaters - 1, Collections.frequency(statuses, 400), "round " + round + " statuses " + statuses);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // A delete and a receive that arrive at the same time must not both get the message: either the
    // delete wins and the receive finds nothing, or the receive wins and its new pop receipt makes the
    // delete fail. Otherwise two consumers process one message. There is one receiver, so only the race
    // between delete and receive can fail this test.
    @Test
    void deleteRacingAReceiveLetsOnlyOneConsumerHaveTheMessage() throws Exception {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 100; round++) {
                // Put Message returns a pop receipt that deletes the message until a receive replaces it.
                Response sent = sendMessage("contested-" + round);
                String messageId = sent.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
                String popReceipt = sent.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

                List<Callable<Integer>> consumers = List.of(
                    () -> given()
                        .when().delete("/{account}/{queue}/messages/{id}?popreceipt={receipt}",
                            ACCOUNT, QUEUE, messageId, popReceipt)
                        .then().statusCode(anyOf(equalTo(204), equalTo(400)))
                        .extract().statusCode() == 204 ? 1 : 0,
                    () -> given()
                        .when().get("/{account}/{queue}/messages?visibilitytimeout=600", ACCOUNT, QUEUE)
                        .then().statusCode(200)
                        .extract().xmlPath().getList("QueueMessagesList.QueueMessage.MessageId").size());

                List<Integer> taken = runAtOnce(pool, consumers);
                assertEquals(1, taken.get(0) + taken.get(1),
                    "round " + round + ": deleted " + taken.get(0) + ", received " + taken.get(1));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // A receive that read the messages just before Clear Messages removed them must not write them back
    // hidden, or they reappear once their visibility timeout ends.
    @Test
    void clearRacingAReceiveLeavesNoMessageBehind() throws Exception {
        int receivers = 7;
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        ExecutorService pool = Executors.newFixedThreadPool(1 + receivers);
        try {
            for (int round = 0; round < 30; round++) {
                sendAll(pool, "round" + round + "-", 32);
                List<Callable<Integer>> calls = new ArrayList<>();
                calls.add(() -> given().when().delete("/{account}/{queue}/messages", ACCOUNT, QUEUE).statusCode());
                for (int receiver = 0; receiver < receivers; receiver++) {
                    calls.add(() -> given()
                        .when().get("/{account}/{queue}/messages?numofmessages=32&visibilitytimeout=600", ACCOUNT, QUEUE)
                        .statusCode());
                }

                List<Integer> statuses = runAtOnce(pool, calls);
                assertEquals(204, statuses.get(0), "round " + round + " statuses " + statuses);
                assertEquals(receivers, Collections.frequency(statuses, 200), "round " + round + " statuses " + statuses);
                String left = given()
                    .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
                    .then().statusCode(200)
                    .extract().header("x-ms-approximate-messages-count");
                assertEquals("0", left, "round " + round + ": messages left after Clear Messages");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // Enqueued late in a wall-clock second, a visibility deadline truncated to whole seconds would
    // expire at the next second boundary, well before the requested timeout.
    @Test
    void visibilityTimeoutIsNotTruncatedToWholeSeconds() throws Exception {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        while (System.currentTimeMillis() % 1000 < 700 || System.currentTimeMillis() % 1000 > 750) {
            Thread.sleep(5);
        }
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>sub-second</MessageText></QueueMessage>")
            .post("/{account}/{queue}/messages?visibilitytimeout=1&messagettl=5", ACCOUNT, QUEUE);

        Thread.sleep(400);

        given()
            .when().get("/{account}/{queue}/messages?peekonly=true", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body(not(containsString("sub-second")));
    }

    @Test
    void visibilityTimeoutAboveSevenDaysIsRejected() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE);
        given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>too-long</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages?visibilitytimeout=604801", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .body(containsString("OutOfRangeQueryParameterValue"));

        given()
            .when().get("/{account}/{queue}/messages?visibilitytimeout=10000000000000000", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .body(containsString("OutOfRangeQueryParameterValue"));
    }

    // A bodyless HEAD error must not advertise a content type: the Azure SDK for C++ parses the body
    // whenever content-type contains "xml" without guarding against an empty buffer, and crashes.
    @Test
    void headMissingQueueOmitsContentType() {
        given()
            .when().head("/{account}/{queue}?comp=metadata", ACCOUNT, "no-such-queue")
            .then()
            .statusCode(404)
            .header("Content-Type", nullValue())
            .header("x-ms-error-code", "QueueNotFound");
    }

    // GET is allowed a body, so the <Error> document and its content type must survive.
    @Test
    void getMissingQueueStillReturnsErrorBody() {
        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, "no-such-queue")
            .then()
            .statusCode(404)
            .contentType(containsString("xml"))
            .header("x-ms-error-code", "QueueNotFound")
            .body(containsString("<Code>QueueNotFound</Code>"));
    }

    @Test
    void getQueueAclOfNewQueueReturnsEmptySignedIdentifiers() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body(containsString("<SignedIdentifiers>"))
            .body(not(containsString("<SignedIdentifier>")));
    }

    @Test
    void setQueueAclThenGetReturnsStoredPolicies() {
        given().header("x-ms-meta-owner", "sdk").put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(2, "raup"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(204);

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("SignedIdentifiers.SignedIdentifier.size()", equalTo(2))
            .body("SignedIdentifiers.SignedIdentifier[0].Id", equalTo("policy-0"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Start", equalTo("2026-01-01T00:00:00.0000000Z"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Expiry", equalTo("2027-01-01T00:00:00.0000000Z"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Permission", equalTo("raup"));

        // Policies and metadata share the queue record; rewriting either keeps the other.
        given()
            .header("x-ms-meta-owner", "changed")
            .when().put("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(204);
        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(200).body("SignedIdentifiers.SignedIdentifier.size()", equalTo(2));
        given()
            .when().get("/{account}/{queue}?comp=metadata", ACCOUNT, QUEUE)
            .then().statusCode(200).header("x-ms-meta-owner", equalTo("changed"));
    }

    @Test
    void setQueueAclWithEmptyBodyClearsPolicies() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);
        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .contentType("application/xml")
            .body("")
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(200).body(not(containsString("<SignedIdentifier>")));
    }

    @Test
    void setQueueAclWithMoreThanFivePoliciesIsRejected() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(6, "r"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument")
            .body(containsString("<Code>InvalidXmlDocument</Code>"));

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "rd"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(200).body(not(containsString("<SignedIdentifier>")));
    }

    @Test
    void setQueueAclWithNestedSignedIdentifierIsRejectedAndKeepsStoredPolicies() {
        given().put("/{account}/{queue}", ACCOUNT, QUEUE).then().statusCode(201);
        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then().statusCode(204);

        given()
            .contentType("application/xml")
            .body("<SignedIdentifiers><SignedIdentifier><Id>outer</Id>"
                + "<SignedIdentifier><Id>inner</Id></SignedIdentifier>"
                + "</SignedIdentifier></SignedIdentifiers>")
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, QUEUE)
            .then()
            .statusCode(200)
            .body("SignedIdentifiers.SignedIdentifier.size()", equalTo(1))
            .body("SignedIdentifiers.SignedIdentifier[0].Id", equalTo("policy-0"));
    }

    @Test
    void queueAclOnMissingQueueReturnsQueueNotFoundAndCreatesNothing() {
        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/{queue}?comp=acl", ACCOUNT, "no-such-queue")
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "QueueNotFound");

        given()
            .when().get("/{account}/{queue}?comp=acl", ACCOUNT, "no-such-queue")
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "QueueNotFound")
            .body(containsString("<Code>QueueNotFound</Code>"));

        given()
            .when().get("/{account}?comp=list", ACCOUNT)
            .then().statusCode(200).body(not(containsString("no-such-queue")));
    }

    private static Response sendMessage(String text) {
        return given()
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>" + text + "</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, QUEUE)
            .then().statusCode(201)
            .extract().response();
    }

    @Test
    void aServiceSasWithABadSignatureIsStillServedByDefault() {
        given().when().put("/{account}/{queue}", ACCOUNT, "junk-sas-q").then().statusCode(201);
        String inAnHour = Instant.now().plusSeconds(3600).toString();

        // Read only and signed with nothing: strict-storage-access would refuse both.
        given()
            .queryParam("sv", "2022-11-02").queryParam("sp", "r")
            .queryParam("se", inAnHour).queryParam("sig", "c2lnbmF0dXJl")
            .contentType("application/xml")
            .body("<QueueMessage><MessageText>hi</MessageText></QueueMessage>")
            .when().post("/{account}/{queue}/messages", ACCOUNT, "junk-sas-q")
            .then().statusCode(201);
    }

    @Test
    void aSasOutsideItsTimeWindowIsStillServedByDefault() {
        String hourAgo = Instant.now().minusSeconds(3600).toString();
        String inAnHour = Instant.now().plusSeconds(3600).toString();

        given()
            .queryParam("comp", "list").queryParam("sv", "2022-11-02").queryParam("sp", "r")
            .queryParam("se", hourAgo).queryParam("sig", "c2lnbmF0dXJl")
            .when().get("/{account}", ACCOUNT)
            .then().statusCode(200);
        given()
            .queryParam("comp", "list").queryParam("sv", "2022-11-02").queryParam("sp", "r")
            .queryParam("st", inAnHour).queryParam("se", inAnHour).queryParam("sig", "c2lnbmF0dXJl")
            .when().get("/{account}", ACCOUNT)
            .then().statusCode(200);
    }

    /**
     * Puts {@code count} messages through the pool and returns once all are stored. Put Message takes no
     * queue lock, so sending a round's setup in parallel changes nothing in the race the round then runs;
     * it only spends less time getting there.
     */
    private static void sendAll(ExecutorService pool, String prefix, int count) throws Exception {
        List<Callable<Response>> sends = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String text = prefix + i;
            sends.add(() -> sendMessage(text));
        }
        for (Future<Response> sent : pool.invokeAll(sends)) {
            sent.get();
        }
    }

    /** Releases every call at the same moment and returns their results in the order of the calls. */
    private static <T> List<T> runAtOnce(ExecutorService pool, List<Callable<T>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> pending = new ArrayList<>();
        for (Callable<T> call : calls) {
            pending.add(pool.submit(() -> {
                start.await();
                return call.call();
            }));
        }
        start.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> result : pending) {
            results.add(result.get());
        }
        return results;
    }

    private static String signedIdentifiers(int count, String permission) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers>");
        for (int i = 0; i < count; i++) {
            xml.append("<SignedIdentifier><Id>policy-").append(i).append("</Id><AccessPolicy>")
                .append("<Start>2026-01-01T00:00:00.0000000Z</Start>")
                .append("<Expiry>2027-01-01T00:00:00.0000000Z</Expiry>")
                .append("<Permission>").append(permission).append("</Permission>")
                .append("</AccessPolicy></SignedIdentifier>");
        }
        return xml.append("</SignedIdentifiers>").toString();
    }
}
