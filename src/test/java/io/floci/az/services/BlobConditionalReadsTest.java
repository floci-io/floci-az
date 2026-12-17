package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The ETag conditions of Blob reads: Get Blob, Get Blob Properties and Get Blob Metadata. Unlike a write, a read
 * answers an {@code If-None-Match} that matches with {@code 304 Not Modified}, so a client can revalidate a cached
 * copy (ASP.NET Core Data Protection does this with its key ring), and refuses {@code If-None-Match: *} with
 * {@code 400 UnsatisfiableCondition}, as Azurite's read validator does. A failed {@code If-Match} stays {@code 412}.
 */
@QuarkusTest
class BlobConditionalReadsTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "conditional-reads";
    private static final String BLOB = "keys.xml";
    private static final String OTHER_ETAG = "\"0x0000000000000000\"";

    private String etag;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        etag = given().header("x-ms-blob-type", "BlockBlob").body("<repository/>")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201).extract().header("ETag");
    }

    @Test
    void getBlobWithAMatchingIfNoneMatchIsNotModified() {
        given().header("If-None-Match", etag)
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(304)
            .header("ETag", equalTo(etag))
            .header("x-ms-error-code", equalTo("ConditionNotMet"))
            .body(emptyString());
    }

    @Test
    void getBlobPropertiesWithAMatchingIfNoneMatchIsNotModified() {
        given().header("If-None-Match", etag)
            .head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(304).header("ETag", equalTo(etag));
    }

    @Test
    void getBlobMetadataWithAMatchingIfNoneMatchIsNotModified() {
        given().header("If-None-Match", etag)
            .get("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(304).header("ETag", equalTo(etag));
    }

    @Test
    void aChangedBlobIsReadInFullDespiteTheOldIfNoneMatch() {
        String newEtag = given().header("x-ms-blob-type", "BlockBlob").body("<repository><key/></repository>")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201).extract().header("ETag");

        given().header("If-None-Match", etag)
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200)
            .header("ETag", equalTo(newEtag))
            .body(equalTo("<repository><key/></repository>"));
    }

    @Test
    void getBlobWithIfNoneMatchStarIsAnUnsatisfiableCondition() {
        given().header("If-None-Match", "*")
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", equalTo("UnsatisfiableCondition"));
    }

    @Test
    void getBlobWithAFailedIfMatchIsStillConditionNotMet() {
        given().header("If-Match", OTHER_ETAG)
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", equalTo("ConditionNotMet"));
        given().header("If-Match", etag)
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(equalTo("<repository/>"));
    }
}
