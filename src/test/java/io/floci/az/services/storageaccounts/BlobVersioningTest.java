package io.floci.az.services.storageaccounts;

import io.floci.az.services.blob.BlobServiceHandler;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@DisplayName("Blob: versioning keeps the state each write and delete replaces")
class BlobVersioningTest {

    private static final String ACCOUNT_PATH =
            "/subscriptions/sub-ver/resourceGroups/rg-ver/providers/Microsoft.Storage/storageAccounts/versionsa";
    private static final String API = "?api-version=2025-08-01";
    private static final String BLOB = "/versionsa/docs/a.txt";

    @Inject
    BlobServiceHandler blobHandler;

    @Inject
    StorageAccountArmService accounts;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        createAccount("{}");
        given().put("/versionsa/docs?restype=container").then().statusCode(201);
    }

    private static void createAccount(String properties) {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"kind\":\"StorageV2\",\"sku\":{\"name\":\"Standard_LRS\"},"
                        + "\"properties\":" + properties + "}")
                .put(ACCOUNT_PATH + API).then().statusCode(200);
    }

    private static void versioning(boolean enabled) {
        given().contentType("application/json").body("{\"properties\":{\"isVersioningEnabled\":" + enabled + "}}")
                .put(ACCOUNT_PATH + "/blobServices/default" + API).then().statusCode(200);
    }

    private static String put(String content) {
        return given().header("x-ms-blob-type", "BlockBlob").contentType("text/plain").body(content)
                .put(BLOB).then().statusCode(201).extract().header("x-ms-version-id");
    }

    private static XmlPath list(String query) {
        return given().get("/versionsa/docs?restype=container&comp=list" + query)
                .then().statusCode(200).extract().xmlPath();
    }

    private static List<String> versionIds() {
        return list("&include=versions").getList("EnumerationResults.Blobs.Blob.VersionId", String.class);
    }

    @Test
    void withoutVersioningAWriteReplacesTheBlob() {
        assertNull(put("one"));
        put("two");

        assertEquals(1, list("&include=versions").getInt("EnumerationResults.Blobs.Blob.size()"));
        given().head(BLOB).then().statusCode(200).header("x-ms-version-id", nullValue());
    }

    @Test
    void eachWriteKeepsTheVersionBefore() {
        versioning(true);
        String first = put("one");
        String second = put("two");
        String third = given().header("x-ms-meta-stage", "final").put(BLOB + "?comp=metadata")
                .then().statusCode(200).extract().header("x-ms-version-id");

        assertTrue(first.compareTo(second) < 0 && second.compareTo(third) < 0);
        given().get(BLOB + "?versionid=" + first).then().statusCode(200).body(equalTo("one"))
                .header("x-ms-version-id", first).header("x-ms-is-current-version", nullValue());
        given().get(BLOB).then().statusCode(200).body(equalTo("two")).header("x-ms-version-id", third)
                .header("x-ms-is-current-version", "true").header("x-ms-meta-stage", "final");
        given().get(BLOB + "?versionid=2020-01-01T00:00:00.0000000Z").then().statusCode(404);

        XmlPath versions = list("&include=versions");
        assertEquals(List.of(first, second, third),
                versions.getList("EnumerationResults.Blobs.Blob.VersionId", String.class));
        assertEquals("true", versions.getString("EnumerationResults.Blobs.Blob[2].IsCurrentVersion"));
        assertEquals("", versions.getString("EnumerationResults.Blobs.Blob[0].IsCurrentVersion"));
        assertEquals(third, list("").getString("EnumerationResults.Blobs.Blob.VersionId"));
    }

    @Test
    void everyWriteThatMakesAVersionAnswersItsId() {
        versioning(true);
        given().body("block").put(BLOB + "?comp=block&blockid=MDAx").then().statusCode(201);
        String committed = given().contentType("application/xml")
                .body("<BlockList><Latest>MDAx</Latest></BlockList>").put(BLOB + "?comp=blocklist")
                .then().statusCode(201).extract().header("x-ms-version-id");
        String snapshotted = given().put(BLOB + "?comp=snapshot").then().statusCode(201)
                .extract().header("x-ms-version-id");
        String copied = given().header("x-ms-copy-source", BLOB + "?versionid=" + committed).put(BLOB)
                .then().statusCode(202).extract().header("x-ms-version-id");
        given().header("x-ms-blob-content-type", "text/html").put(BLOB + "?comp=properties")
                .then().statusCode(200);

        assertEquals(List.of(committed, snapshotted, copied), versionIds());
    }

    @Test
    void aBlobAnotherServiceWritesIsVersionedToo() {
        versioning(true);
        String first = put("one");
        assertTrue(blobHandler.putBlockBlob("versionsa", "docs", "a.txt", "two".getBytes(StandardCharsets.UTF_8),
                "text/plain"));

        assertEquals(first, versionIds().getFirst());
        assertEquals(2, versionIds().size());
    }

    @Test
    void aVersionPagesLikeASnapshot() {
        versioning(true);
        String first = put("one");
        String second = put("two");

        XmlPath page = list("&include=versions&maxresults=1");
        assertEquals(first, page.getString("EnumerationResults.Blobs.Blob.VersionId"));
        XmlPath next = given().queryParam("marker", page.getString("EnumerationResults.NextMarker"))
                .get("/versionsa/docs?restype=container&comp=list&include=versions&maxresults=1")
                .then().statusCode(200).extract().xmlPath();
        assertEquals(second, next.getString("EnumerationResults.Blobs.Blob.VersionId"));
        assertEquals("", next.getString("EnumerationResults.NextMarker"));
    }

    @Test
    void aDeletedBlobIsRestoredFromItsLastVersion() {
        versioning(true);
        put("one");
        String last = put("two");
        given().delete(BLOB).then().statusCode(202);

        given().get(BLOB).then().statusCode(404);
        assertEquals(0, list("").getInt("EnumerationResults.Blobs.Blob.size()"));
        assertEquals("", list("&include=versions").getString("EnumerationResults.Blobs.Blob[1].IsCurrentVersion"));

        given().header("x-ms-copy-source", BLOB + "?versionid=" + last).put(BLOB).then().statusCode(202);
        given().get(BLOB).then().statusCode(200).body(equalTo("two"));
        assertEquals(3, versionIds().size());
    }

    @Test
    void onlyAPreviousVersionIsDeletedByItsId() {
        versioning(true);
        String first = put("one");
        String second = put("two");

        given().delete(BLOB + "?versionid=" + second).then().statusCode(403);
        given().delete(BLOB + "?versionid=" + first).then().statusCode(202);
        given().get(BLOB + "?versionid=" + first).then().statusCode(404);
        given().body("x").header("x-ms-blob-type", "BlockBlob").put(BLOB + "?versionid=" + second)
                .then().statusCode(400);
        given().get(BLOB).then().statusCode(200).body(equalTo("two"));
    }

    @Test
    void aBlobKeepsItsTypeUntilItsVersionsAreGone() {
        versioning(true);
        String first = put("one");
        String second = put("two");

        assertTypeRefused(append(BLOB));
        given().get(BLOB).then().statusCode(200).body(equalTo("two")).header("x-ms-version-id", second);

        given().delete(BLOB).then().statusCode(202);
        assertTypeRefused(append(BLOB));
        append("/versionsa/docs/log").statusCode(201);
        assertTypeRefused(given().header("x-ms-copy-source", "/versionsa/docs/log").put(BLOB).then());
        String dfs = "versionsa.dfs.core.windows.net";
        given().header("Host", dfs).put("/docs/a.txt?resource=file&blobType=AppendBlob").then().statusCode(409);
        given().header("Host", dfs).header("x-ms-rename-source", "/docs/log").put("/docs/a.txt")
                .then().statusCode(409);
        given().get(BLOB).then().statusCode(404);
        given().head("/versionsa/docs/log").then().statusCode(200);
        assertEquals(List.of(first, second), versionIds().subList(0, 2));

        versioning(false);
        assertTypeRefused(append(BLOB));
        given().delete(BLOB + "?versionid=" + first).then().statusCode(202);
        assertTypeRefused(append(BLOB));
        given().delete(BLOB + "?versionid=" + second).then().statusCode(202);
        append(BLOB).statusCode(201);
        given().head(BLOB).then().statusCode(200).header("x-ms-blob-type", "AppendBlob");
    }

    @Test
    void withoutVersionsABlobIsReplacedByAnotherType() {
        put("one");
        append(BLOB).statusCode(201);

        versioning(true);
        given().header("x-ms-blob-type", "BlockBlob").body("two").put(BLOB).then().statusCode(409);
        given().body("block").put(BLOB + "?comp=block&blockid=MDAx").then().statusCode(201);
        assertTypeRefused(given().contentType("application/xml")
                .body("<BlockList><Latest>MDAx</Latest></BlockList>").put(BLOB + "?comp=blocklist").then());
        given().head(BLOB).then().statusCode(200).header("x-ms-blob-type", "AppendBlob");
    }

    private static ValidatableResponse append(String blob) {
        return given().header("x-ms-blob-type", "AppendBlob").put(blob).then();
    }

    private static void assertTypeRefused(ValidatableResponse response) {
        response.statusCode(409).header("x-ms-error-code", "InvalidBlobType");
    }

    @Test
    void aBlobFromBeforeVersioningBecomesAVersionWhenItChanges() {
        put("before");
        versioning(true);
        given().head(BLOB).then().header("x-ms-version-id", nullValue());
        String current = put("after");

        List<String> versions = versionIds();
        assertEquals(2, versions.size());
        assertEquals(current, versions.get(1));
        given().get(BLOB + "?versionid=" + versions.get(0)).then().statusCode(200).body(equalTo("before"));
    }

    @Test
    void theBlockListOfAVersionLeavesOutTheStagedBlocks() {
        versioning(true);
        given().body("block").put(BLOB + "?comp=block&blockid=MDAx").then().statusCode(201);
        String committed = given().contentType("application/xml")
                .body("<BlockList><Latest>MDAx</Latest></BlockList>").put(BLOB + "?comp=blocklist")
                .then().statusCode(201).extract().header("x-ms-version-id");
        given().body("staged").put(BLOB + "?comp=block&blockid=MDAy").then().statusCode(201);

        given().get(BLOB + "?comp=blocklist&blocklisttype=all&versionid=" + committed).then().statusCode(200)
                .body("BlockList.CommittedBlocks.Block.Name", equalTo("MDAx"))
                .body("BlockList.UncommittedBlocks.Block.size()", equalTo(0));
    }

    @Test
    void theDataLakeEndpointKeepsNoVersions() {
        versioning(true);
        String replaced = put("one");
        String dfs = "versionsa.dfs.core.windows.net";
        given().header("Host", dfs).head("/docs/a.txt?versionid=" + replaced).then().statusCode(400);
        given().header("Host", dfs).header("x-ms-rename-source", "/docs/a.txt").put("/docs/b.txt")
                .then().statusCode(201);

        given().head("/versionsa/docs/b.txt").then().statusCode(200).header("x-ms-version-id", nullValue());
        given().get(BLOB + "?versionid=" + replaced).then().statusCode(404);
    }

    @Test
    void aSettingThatIsNotABooleanLeavesTheOneBefore() {
        versioning(true);
        for (String setting : List.of("\"true\"", "1", "{}")) {
            given().contentType("application/json").body("{\"properties\":{\"isVersioningEnabled\":" + setting + "}}")
                    .put(ACCOUNT_PATH + "/blobServices/default" + API).then().statusCode(400);
        }

        given().get(ACCOUNT_PATH + "/blobServices/default" + API).then().statusCode(200)
                .body("properties.isVersioningEnabled", equalTo(true));
        assertNotNull(put("one"));
    }

    @Test
    void turningVersioningOffKeepsTheVersionsAndMakesNoMore() {
        versioning(true);
        String first = put("one");
        versioning(false);
        assertNull(put("two"));
        put("three");

        given().get(BLOB + "?versionid=" + first).then().statusCode(200).body(equalTo("one"));
        assertEquals(2, list("&include=versions").getInt("EnumerationResults.Blobs.Blob.size()"));
    }

    @Test
    void theSettingComesBackAtStartupAndGoesWithTheAccount() {
        versioning(true);
        blobHandler.setVersioningEnabled("versionsa", false);
        accounts.restoreHierarchicalNamespaces(null);
        assertNotNull(put("one"));

        given().delete(ACCOUNT_PATH + API).then().statusCode(200);
        createAccount("{}");
        given().put("/versionsa/docs?restype=container").then().statusCode(201);
        assertNull(put("two"));
        assertEquals(1, list("&include=versions").getInt("EnumerationResults.Blobs.Blob.size()"));
    }

    @Test
    void anAccountWithAHierarchicalNamespaceMakesNoVersions() {
        given().delete(ACCOUNT_PATH + API).then().statusCode(200);
        createAccount("{\"isHnsEnabled\":true}");
        given().put("/versionsa/docs?restype=container").then().statusCode(201);
        versioning(true);

        assertNull(put("one"));
    }
}
