package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Guards the blob dispatch against the catch-all {@code PUT} that used to fall through to
 * {@code putBlob} for every unrecognised {@code comp} value.
 *
 * <p>Azure's blob endpoint multiplexes many operations onto {@code PUT /{container}/{blob}},
 * discriminated by {@code comp} (lease, snapshot, properties, tier, tags, page) or by
 * a header ({@code x-ms-copy-source}). Before this guard unimplemented operations
 * were routed to {@code putBlob}, which <em>replaced the blob with the request body</em>,
 * usually empty, and answered {@code 201 Created}. The SDK saw success while the data was gone.
 *
 * <p>These tests pin the two invariants that matter: an unimplemented operation must (1) not be
 * mistaken for a PutBlob, and (2) leave existing content untouched. Implementing any of these
 * operations for real should replace the corresponding {@code 501} expectation — not delete it.
 */
@QuarkusTest
public class BlobCompDispatchTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "comp-dispatch";
    private static final String BLOB = "victim.txt";
    private static final String CONTENT = "original content";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
                .then().statusCode(201);
        given()
                .header("x-ms-blob-type", "BlockBlob")
                .contentType("text/plain")
                .body(CONTENT)
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(201);
    }

    private void assertBlobIntact() {
        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(200).body(equalTo(CONTENT));
    }

    /**
     * Every {@code comp} Azure defines on {@code PUT /{container}/{blob}} that floci-az does not
     * implement. Each one used to be answered by putBlob with a 201 and an empty body.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "page", "undelete", "expiry", "seal"
    })
    void unimplementedBlobCompIsNotMistakenForPutBlob(String comp) {
        given()
                .when().put("/{account}/{container}/{blob}?comp={comp}", ACCOUNT, CONTAINER, BLOB, comp)
                .then().statusCode(501);

        assertBlobIntact();
    }

    @Test
    void getBlobTagsIsNotMistakenForGetBlob() {
        given()
                .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
                .then()
                .statusCode(200)
                .contentType("application/xml")
                .body(not(containsString(CONTENT)))
                .body(containsString("<TagSet></TagSet>"));
    }

    @Test
    void setBlobTagsIsNotMistakenForPutBlob() {
        given()
                .contentType("application/xml")
                .body("<Tags><TagSet><Tag><Key>env</Key><Value>prod</Value></Tag></TagSet></Tags>")
                .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(204);

        assertBlobIntact();
    }

    @Test
    void findBlobsByTagsInContainerIsNotMistakenForGetContainer() {
        given()
                .queryParam("where", "env='prod'")
                .when().get("/{account}/{container}?restype=container&comp=blobs", ACCOUNT, CONTAINER)
                .then()
                .statusCode(200)
                .body("EnumerationResults.Where", equalTo("env='prod'"));
    }

    @Test
    void findBlobsByTagsInAccountIsNotMistakenForAnotherServiceOperation() {
        given()
                .queryParam("where", "env='prod'")
                .when().get("/{account}?comp=blobs", ACCOUNT)
                .then()
                .statusCode(200)
                .body("EnumerationResults.Where", equalTo("env='prod'"));
    }

    @Test
    void appendBlockOnBlockBlobIsNotMistakenForPutBlob() {
        given()
                .body("appended content")
                .when().put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
                .then()
                .statusCode(409)
                .header("x-ms-error-code", equalTo("InvalidBlobType"));

        assertBlobIntact();
    }

    @Test
    void copyBlobIsNotMistakenForPutBlob() {
        given()
                .header("x-ms-copy-source",
                        "http://127.0.0.1:4577/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "copy-target.txt")
                .then().statusCode(202);

        // The copy holds the source's bytes: Put Blob would have replaced it with the empty request body.
        assertBlobIntact();
        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "copy-target.txt")
                .then().statusCode(200).body(equalTo(CONTENT));
    }

    @Test
    void putBlobFromUrlIsNotMistakenForPutBlob() {
        given()
                .header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source",
                        "http://127.0.0.1:4577/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "from-url.txt")
                .then().statusCode(201);

        // The new blob holds the source's bytes: Put Blob would have stored the empty request body.
        assertBlobIntact();
        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "from-url.txt")
                .then().statusCode(200).body(equalTo(CONTENT));
    }

    @Test
    void aCopySourceWithANonBlockBlobTypeIsNotMistakenForPutBlob() {
        given()
                .header("x-ms-blob-type", "AppendBlob")
                .header("x-ms-copy-source",
                        "http://127.0.0.1:4577/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "appended.txt")
                .then().statusCode(501);

        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "appended.txt")
                .then().statusCode(404);
    }

    @Test
    void putBlockFromUrlStagesTheSourceRatherThanTheEmptyBody() {
        String blockId = Base64.getEncoder().encodeToString("only".getBytes(StandardCharsets.UTF_8));
        given()
                .header("x-ms-copy-source",
                        "http://127.0.0.1:4577/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
                .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                        ACCOUNT, CONTAINER, "staged.txt", blockId)
                .then().statusCode(201);
        given()
                .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
                .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, "staged.txt")
                .then().statusCode(201);

        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "staged.txt")
                .then().statusCode(200).body(equalTo(CONTENT));
    }

    @Test
    void appendBlockFromUrlIsNotMistakenForAnAppend() {
        given()
                .header("x-ms-blob-type", "AppendBlob")
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "log.txt")
                .then().statusCode(201);
        given()
                .body("first")
                .when().put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, "log.txt")
                .then().statusCode(201);

        given()
                .header("x-ms-copy-source",
                        "http://127.0.0.1:4577/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
                .when().put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, "log.txt")
                .then().statusCode(501);

        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "log.txt")
                .then().statusCode(200).body(equalTo("first"));
    }

    @Test
    void datalakeRenameIsNotMistakenForPutBlob() {
        given()
                .header("Host", ACCOUNT + ".blob.core.windows.net")
                .header("x-ms-rename-source", "/" + CONTAINER + "/" + BLOB)
                .when().put("/{container}/{blob}", CONTAINER, "renamed.txt")
                .then().statusCode(501);

        assertBlobIntact();
        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "renamed.txt")
                .then().statusCode(404);
    }

    /**
     * Container-level ops are discriminated the same way, but the old ladder tested
     * {@code restype=container} <em>before</em> any {@code comp}, so SetContainerMetadata and
     * SetContainerAccessPolicy both landed in createContainer and answered 409 — a hard failure for
     * {@code containerClient.setMetadata()}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"rename", "undelete"})
    void unimplementedContainerCompIsNotMistakenForCreateContainer(String comp) {
        given()
                .when().put("/{account}/{container}?restype=container&comp={comp}",
                        ACCOUNT, CONTAINER, comp)
                .then().statusCode(501);
    }

    @Test
    void setContainerMetadataIsNotMistakenForCreateContainer() {
        given()
                .header("x-ms-meta-k", "v")
                .when().put("/{account}/{container}?restype=container&comp=metadata", ACCOUNT, CONTAINER)
                .then().statusCode(200);
        assertBlobIntact();
    }

    @Test
    void getContainerMetadataIsNotMistakenForAnotherContainerRead() {
        given()
                .when().get("/{account}/{container}?restype=container&comp=metadata", ACCOUNT, CONTAINER)
                .then().statusCode(200).body(equalTo(""));
    }

    /**
     * GetContainerAccessPolicy used to fall to getContainer and answer 200 with an empty body,
     * which the SDK then failed to deserialise as SignedIdentifiers.
     */
    @ParameterizedTest
    @ValueSource(strings = {"rename", "undelete"})
    void unimplementedContainerCompOnGetIsNotMistakenForGetContainer(String comp) {
        given()
                .when().get("/{account}/{container}?restype=container&comp={comp}",
                        ACCOUNT, CONTAINER, comp)
                .then().statusCode(501);
    }

    @Test
    void dataLakeListPathsDoesNotClaimUnimplementedCompOperation() {
        given()
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .when().get("/{container}?resource=filesystem&recursive=true&comp=acl", CONTAINER)
                .then().statusCode(501);
    }

    // --- the operations that ARE implemented must keep working ---

    @Test
    void putBlobStillWorks() {
        given()
                .header("x-ms-blob-type", "BlockBlob")
                .contentType("text/plain")
                .body("replacement")
                .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(201);

        given()
                .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(200).body(equalTo("replacement"));
    }

    @Test
    void setBlobMetadataStillWorks() {
        given()
                .header("x-ms-meta-owner", "compat")
                .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(200);

        given()
                .when().get("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(200).header("x-ms-meta-owner", "compat");

        assertBlobIntact();
    }

    @Test
    void getContainerPropertiesStillWorks() {
        given()
                .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
                .then().statusCode(200);
    }

    @Test
    void listBlobsStillWorks() {
        given()
                .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
                .then().statusCode(200);
    }
}
