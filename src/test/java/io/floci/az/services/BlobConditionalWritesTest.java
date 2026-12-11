package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * The conditional headers of Blob writes: Put Block List takes Put Blob's destination checks, and every write
 * evaluates {@code If-Modified-Since} and {@code If-Unmodified-Since} against the blob's {@code Last-Modified}.
 * The expected answers follow {@code BlockBlob_CommitBlockList} and the other writes in the Blob spec, which
 * declare all four headers, and Azurite's write validator (412 ConditionNotMet, 409 BlobAlreadyExists for a
 * create-only commit over an existing blob).
 */
@QuarkusTest
class BlobConditionalWritesTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "conditional-writes";
    /** IMF-fixdate, the HTTP date the SDKs send (a two-digit day, unlike {@code RFC_1123_DATE_TIME}). */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
    }

    @Test
    void aCreateOnlyCommitOverAnExistingBlobIsBlobAlreadyExistsAndLeavesItUnchanged() {
        putBlob("staged.txt", "original");
        stageBlock("staged.txt", "block-1", "replacement");

        given()
            .header("If-None-Match", "*")
            .body(blockList("block-1"))
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, "staged.txt")
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobAlreadyExists");

        assertContent("staged.txt", "original");
    }

    @Test
    void aCreateOnlyCommitOfANewBlobIsCreated() {
        stageBlock("fresh.txt", "block-1", "fresh");

        given()
            .header("If-None-Match", "*")
            .body(blockList("block-1"))
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, "fresh.txt")
            .then()
            .statusCode(201);

        assertContent("fresh.txt", "fresh");
    }

    @Test
    void aCommitWithAStaleIfMatchIsConditionNotMet() {
        putBlob("etag.txt", "original");
        stageBlock("etag.txt", "block-1", "replacement");

        given()
            .header("If-Match", "\"0x0000000000000000\"")
            .body(blockList("block-1"))
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, "etag.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        assertContent("etag.txt", "original");
    }

    @Test
    void aCommitGuardedByAnOlderIfUnmodifiedSinceIsConditionNotMet() {
        putBlob("dated.txt", "original");
        stageBlock("dated.txt", "block-1", "replacement");

        given()
            .header("If-Unmodified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .body(blockList("block-1"))
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, "dated.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        assertContent("dated.txt", "original");
    }

    @Test
    void setMetadataGuardedByAnOlderIfUnmodifiedSinceIsConditionNotMetAndWritesNothing() {
        putBlob("meta.txt", "content");

        given()
            .header("If-Unmodified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "someone")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "meta.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        given().when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "meta.txt")
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", nullValue());
    }

    @Test
    void setMetadataWithALaterIfUnmodifiedSinceOrAnEarlierIfModifiedSinceIsApplied() {
        putBlob("meta.txt", "content");

        given()
            .header("If-Unmodified-Since", httpDate(Instant.now().plus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "first")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "meta.txt")
            .then()
            .statusCode(200);
        given()
            .header("If-Modified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "second")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "meta.txt")
            .then()
            .statusCode(200);

        given().when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "meta.txt")
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", "second");
    }

    @Test
    void aWriteGuardedByAFutureIfModifiedSinceIsConditionNotMet() {
        putBlob("future.txt", "content");

        given()
            .header("If-Modified-Since", httpDate(Instant.now().plus(Duration.ofHours(1))))
            .header("x-ms-blob-content-type", "text/plain")
            .when().put("/{account}/{container}/{blob}?comp=properties", ACCOUNT, CONTAINER, "future.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");
    }

    @Test
    void aDeleteGuardedByAnOlderIfUnmodifiedSinceIsConditionNotMetAndKeepsTheBlob() {
        putBlob("keep.txt", "content");

        given()
            .header("If-Unmodified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "keep.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        assertContent("keep.txt", "content");
    }

    /** RFC 9110 5.6.7 has a recipient accept the two obsolete HTTP-date forms too: RFC 850 and asctime. */
    @ParameterizedTest
    @ValueSource(strings = {"Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994"})
    void anOlderIfUnmodifiedSinceInALegacyDateFormIsConditionNotMetToo(String legacyDate) {
        putBlob("legacy.txt", "content");

        given()
            .header("If-Unmodified-Since", legacyDate)
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "legacy.txt")
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        assertContent("legacy.txt", "content");
    }

    @Test
    void aDateConditionOnABlobThatDoesNotExistYetIsNotEvaluated() {
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("If-Unmodified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .body("new")
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "new.txt")
            .then()
            .statusCode(201);

        assertContent("new.txt", "new");
    }

    @Test
    void aDateThatDoesNotParseIsNotACondition() {
        putBlob("garbled.txt", "content");

        given()
            .header("If-Unmodified-Since", "not a date")
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "garbled.txt")
            .then()
            .statusCode(202);
    }

    @Test
    void aMatchingIfMatchDecidesTheWriteWhateverItsIfUnmodifiedSinceSays() {
        String etag = putBlob("decided.txt", "content");

        given()
            .header("If-Match", etag)
            .header("If-Unmodified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "someone")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "decided.txt")
            .then()
            .statusCode(200);
    }

    @Test
    void aNonMatchingIfNoneMatchDecidesTheWriteWhateverItsIfModifiedSinceSays() {
        putBlob("decided.txt", "content");

        given()
            .header("If-None-Match", "\"0x0000000000000000\"")
            .header("If-Modified-Since", httpDate(Instant.now().plus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "someone")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "decided.txt")
            .then()
            .statusCode(200);
    }

    @Test
    void aMixedPairOfConditionsIsMultipleConditionHeadersNotSupported() {
        String etag = putBlob("mixed.txt", "content");

        given()
            .header("If-Match", etag)
            .header("If-Modified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "mixed.txt")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "MultipleConditionHeadersNotSupported");

        assertContent("mixed.txt", "content");
    }

    @Test
    void threeConditionsAreMultipleConditionHeadersNotSupported() {
        String etag = putBlob("three.txt", "content");

        given()
            .header("If-Match", etag)
            .header("If-Unmodified-Since", httpDate(Instant.now().plus(Duration.ofHours(1))))
            .header("If-Modified-Since", httpDate(Instant.now().minus(Duration.ofHours(1))))
            .header("x-ms-meta-owner", "someone")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, "three.txt")
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "MultipleConditionHeadersNotSupported");
    }

    /** Uploads a block blob and returns its ETag. */
    private static String putBlob(String blob, String content) {
        return given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(content)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, blob)
            .then()
            .statusCode(201)
            .extract().header("ETag");
    }

    private static void stageBlock(String blob, String block, String content) {
        given()
            .body(content)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}", ACCOUNT, CONTAINER, blob,
                    blockId(block))
            .then()
            .statusCode(201);
    }

    private static String blockList(String block) {
        return "<BlockList><Latest>" + blockId(block) + "</Latest></BlockList>";
    }

    private static String blockId(String block) {
        return Base64.getEncoder().encodeToString(block.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertContent(String blob, String content) {
        given().when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, blob)
            .then()
            .statusCode(200)
            .body(equalTo(content));
    }

    private static String httpDate(Instant instant) {
        return HTTP_DATE.format(instant);
    }
}
