package io.floci.az.services.storageaccounts;

import io.floci.az.services.blob.BlobServiceHandler;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@DisplayName("Blob: soft delete keeps what is deleted or overwritten for the retention period")
class SoftDeletedBlobsTest {

    private static final String ACCOUNT_PATH =
            "/subscriptions/sub-soft/resourceGroups/rg-soft/providers/Microsoft.Storage/storageAccounts/softsa";
    private static final String SERVICE_PATH = ACCOUNT_PATH + "/blobServices/default";
    private static final String API = "?api-version=2025-08-01";
    private static final String SERVICE_PROPERTIES = "/softsa?restype=service&comp=properties";
    private static final String BLOB = "/softsa/docs/a.txt";

    @Inject
    BlobServiceHandler blobHandler;

    @Inject
    StorageAccountArmService accounts;

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        createAccount("{}");
    }

    private static void createAccount(String properties) {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"kind\":\"StorageV2\",\"sku\":{\"name\":\"Standard_LRS\"},"
                        + "\"properties\":" + properties + "}")
                .put(ACCOUNT_PATH + API).then().statusCode(200);
        given().put("/softsa/docs?restype=container").then().statusCode(201);
    }

    private static void retain(String policy, boolean versioning) {
        given().contentType("application/json")
                .body("{\"properties\":{\"deleteRetentionPolicy\":" + policy + ",\"isVersioningEnabled\":"
                        + versioning + "}}")
                .put(SERVICE_PATH + API).then().statusCode(200);
    }

    private static void softDelete() {
        retain("{\"enabled\":true,\"days\":7}", false);
    }

    private static void put(String content) {
        given().header("x-ms-blob-type", "BlockBlob").contentType("text/plain").body(content)
                .put(BLOB).then().statusCode(201);
    }

    private static String snapshot() {
        return given().put(BLOB + "?comp=snapshot").then().statusCode(201).extract().header("x-ms-snapshot");
    }

    private static void undelete() {
        given().put(BLOB + "?comp=undelete").then().statusCode(200);
    }

    /** Each listed entry as {@code content length:deleted}, in order. */
    private static List<String> list(String include) {
        XmlPath listing = given().get("/softsa/docs?restype=container&comp=list&include=" + include)
                .then().statusCode(200).extract().xmlPath();
        String blob = "EnumerationResults.Blobs.Blob[%d].%s";
        return IntStream.range(0, listing.getInt("EnumerationResults.Blobs.Blob.size()"))
                .mapToObj(i -> listing.getString(blob.formatted(i, "Properties.Content-Length"))
                        + ":" + listing.getString(blob.formatted(i, "Deleted")))
                .toList();
    }

    @Test
    void withoutAPolicyADeleteIsPermanent() {
        put("one");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", nullValue());

        assertEquals(List.of(), list("deleted"));
        given().put(BLOB + "?comp=undelete").then().statusCode(404).header("x-ms-error-code", "BlobNotFound");
        given().put("/softsa/none/a.txt?comp=undelete").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
        put("two");
        undelete();
        given().get(BLOB).then().statusCode(200).body(equalTo("two"));
    }

    @Test
    void aDeletedBlobIsListedAndRestoredAsItWas() {
        softDelete();
        put("one");
        String etag = given().head(BLOB).then().extract().header("ETag");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", "false");

        given().get(BLOB).then().statusCode(404);
        given().delete(BLOB).then().statusCode(404);
        given().header("x-ms-access-tier", "Cool").put(BLOB + "?comp=tier").then().statusCode(404);
        given().header("x-ms-copy-source", BLOB).put("/softsa/docs/b.txt").then().statusCode(404);
        assertEquals(List.of(), list(""));
        given().get("/softsa/docs?restype=container&comp=list&include=deleted").then().statusCode(200)
                .body("EnumerationResults.Blobs.Blob.Name", equalTo("a.txt"))
                .body("EnumerationResults.Blobs.Blob.Deleted", equalTo("true"))
                .body("EnumerationResults.Blobs.Blob.Properties.DeletedTime", containsString("GMT"))
                .body("EnumerationResults.Blobs.Blob.Properties.RemainingRetentionDays", equalTo("6"));

        undelete();
        given().get(BLOB).then().statusCode(200).body(equalTo("one")).header("ETag", etag);
        assertEquals(List.of("3:"), list("deleted"));
    }

    @Test
    void deletedSnapshotsAreListedWithBothOptionsAndRestoredTogether() {
        softDelete();
        put("one");
        String first = snapshot();
        snapshot();
        given().delete(BLOB + "?snapshot=" + first).then().statusCode(202)
                .header("x-ms-delete-type-permanent", "false");
        given().get(BLOB + "?snapshot=" + first).then().statusCode(404);
        assertEquals(List.of("3:"), list("deleted"));
        assertEquals(List.of("3:", "3:"), list("snapshots"));
        assertEquals(List.of("3:true", "3:", "3:"), list("snapshots,deleted"));

        given().header("x-ms-delete-snapshots", "only").delete(BLOB).then().statusCode(202);
        assertEquals(List.of("3:true", "3:true", "3:"), list("snapshots,deleted"));
        undelete();
        assertEquals(List.of("3:", "3:", "3:"), list("snapshots,deleted"));

        given().header("x-ms-delete-snapshots", "include").delete(BLOB).then().statusCode(202);
        assertEquals(List.of("3:true", "3:true", "3:true"), list("snapshots,deleted"));
        undelete();
        given().get(BLOB + "?snapshot=" + first).then().statusCode(200).body(equalTo("one"));
    }

    @Test
    void anOverwriteLeavesASoftDeletedSnapshotAndAMetadataWriteNone() {
        softDelete();
        put("1");
        given().header("x-ms-meta-stage", "final").put(BLOB + "?comp=metadata").then().statusCode(200);
        given().header("x-ms-blob-content-type", "text/html").put(BLOB + "?comp=properties").then().statusCode(200);
        assertEquals(List.of("1:"), list("snapshots,deleted"));

        put("22");
        given().body("333").put(BLOB + "?comp=block&blockid=MDAx").then().statusCode(201);
        given().body("<BlockList><Latest>MDAx</Latest></BlockList>").put(BLOB + "?comp=blocklist")
                .then().statusCode(201);
        given().header("x-ms-copy-source", BLOB).put(BLOB).then().statusCode(202);
        assertEquals(List.of("1:true", "2:true", "3:true", "3:"), list("snapshots,deleted"));

        given().delete(BLOB).then().statusCode(202);
        put("4444");
        assertEquals(List.of("4:"), list("deleted"));
        undelete();
        assertEquals(List.of("1:", "2:", "3:", "3:", "4:"), list("snapshots"));
    }

    @Test
    void withVersioningOnlyADeletedVersionIsSoftDeleted() {
        retain("{\"enabled\":true,\"days\":7}", true);
        put("1");
        String first = given().head(BLOB).then().extract().header("x-ms-version-id");
        put("22");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", nullValue());
        assertEquals(List.of(), list("deleted"));
        assertEquals(List.of("1:", "2:"), list("versions,snapshots,deleted"));

        given().delete(BLOB + "?versionid=" + first).then().statusCode(202)
                .header("x-ms-delete-type-permanent", "false");
        given().get(BLOB + "?versionid=" + first).then().statusCode(404);
        assertEquals(List.of("2:"), list("versions"));
        assertEquals(List.of("1:true", "2:"), list("versions,deleted"));

        undelete();
        given().get(BLOB + "?versionid=" + first).then().statusCode(200).body(equalTo("1"));
        given().get(BLOB).then().statusCode(404);
    }

    @Test
    void softDeletedVersionsDoNotComeBackNextToABlobOfAnotherType() {
        retain("{\"enabled\":true,\"days\":7}", true);
        put("1");
        String version = given().head(BLOB).then().statusCode(200).extract().header("x-ms-version-id");
        given().delete(BLOB).then().statusCode(202);
        given().header("x-ms-blob-type", "AppendBlob").put(BLOB).then().statusCode(409)
                .header("x-ms-error-code", "InvalidBlobType");

        given().delete(BLOB + "?versionid=" + version).then().statusCode(202);
        given().header("x-ms-blob-type", "AppendBlob").put(BLOB).then().statusCode(201);
        given().put(BLOB + "?comp=undelete").then().statusCode(200);

        given().get(BLOB + "?versionid=" + version).then().statusCode(404);
        given().head(BLOB).then().statusCode(200).header("x-ms-blob-type", "AppendBlob");
    }

    /** The versions stay soft-deleted, so they come back once the path is gone. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void softDeletedVersionsDoNotComeBackNextToADataLakePathOfAnotherType(boolean renamed) {
        retain("{\"enabled\":true,\"days\":7}", true);
        put("1");
        String version = given().head(BLOB).then().statusCode(200).extract().header("x-ms-version-id");
        given().delete(BLOB).then().statusCode(202);
        given().delete(BLOB + "?versionid=" + version).then().statusCode(202);
        retain("{\"enabled\":false}", true);
        String host = "softsa.dfs.core.windows.net";
        if (renamed) {
            given().header("x-ms-blob-type", "AppendBlob").put("/softsa/docs/b.txt").then().statusCode(201);
            given().header("Host", host).header("x-ms-rename-source", "/docs/b.txt").put("/docs/a.txt")
                    .then().statusCode(201);
        } else {
            given().header("Host", host).put("/docs/a.txt?resource=file&blobType=appendblob").then().statusCode(201);
        }

        undelete();
        given().get(BLOB + "?versionid=" + version).then().statusCode(404);
        given().head(BLOB).then().statusCode(200).header("x-ms-blob-type", "AppendBlob");

        given().header("Host", host).delete("/docs/a.txt").then().statusCode(202);
        undelete();
        given().get(BLOB + "?versionid=" + version).then().statusCode(200).body(equalTo("1"));
    }

    @Test
    void onlyASoftDeletedSnapshotIsDeletedPermanentlyWhereAllowed() {
        softDelete();
        put("one");
        String snapshot = snapshot();
        String permanently = BLOB + "?deletetype=permanent";
        given().delete(BLOB + "?snapshot=" + snapshot).then().statusCode(202);
        given().delete(permanently + "&snapshot=" + snapshot).then().statusCode(409);

        retain("{\"enabled\":true,\"days\":7,\"allowPermanentDelete\":true}", false);
        String live = snapshot();
        given().delete(permanently).then().statusCode(409);
        given().delete(permanently + "&snapshot=" + live).then().statusCode(409);
        given().delete(BLOB + "?deletetype=now&snapshot=" + snapshot).then().statusCode(400);
        given().delete(permanently + "&snapshot=" + snapshot).then().statusCode(202)
                .header("x-ms-delete-type-permanent", "true");
        assertEquals(List.of("3:", "3:"), list("snapshots,deleted"));
    }

    @Test
    void aPermanentDeleteReachesOnlyTheBlobItNamesAndHonorsConditions() {
        retain("{\"enabled\":true,\"days\":7,\"allowPermanentDelete\":true}", false);
        String other = "/softsa/docs/a.txt:b";
        given().header("x-ms-blob-type", "BlockBlob").body("one").put(other).then().statusCode(201);
        String snapshot = given().put(other + "?comp=snapshot").then().statusCode(201).extract().header("x-ms-snapshot");
        String etag = given().head(other).then().extract().header("ETag");
        given().delete(other + "?snapshot=" + snapshot).then().statusCode(202);

        given().delete(BLOB + "?deletetype=permanent&snapshot=b:" + snapshot).then().statusCode(409);
        String permanently = other + "?deletetype=permanent&snapshot=" + snapshot;
        given().header("If-Match", "\"stale\"").delete(permanently).then().statusCode(412);
        assertEquals(List.of("3:true", "3:"), list("snapshots,deleted"));
        given().header("If-Match", etag).delete(permanently).then().statusCode(202);
        assertEquals(List.of("3:"), list("snapshots,deleted"));
    }

    @Test
    void aBlobDeletedBeforeADataLakePathTookItsPlaceComesBackAsASnapshot() {
        softDelete();
        put("one");
        given().delete(BLOB).then().statusCode(202);
        retain("{\"enabled\":false}", false);
        String host = "softsa.dfs.core.windows.net";
        given().header("Host", host).put("/docs/a.txt?resource=file").then().statusCode(201);
        given().header("Host", host).delete("/docs/a.txt").then().statusCode(202);

        undelete();
        given().get(BLOB).then().statusCode(404);
        assertEquals(List.of("3:"), list("snapshots"));
    }

    @Test
    void aRefusedPolicyLeavesTheOneBefore() {
        softDelete();
        for (String days : List.of("0", "366", "7.5", "4294967303", "\"7\"")) {
            given().contentType("application/json")
                    .body("{\"properties\":{\"deleteRetentionPolicy\":{\"enabled\":true,\"days\":" + days + "}}}")
                    .put(SERVICE_PATH + API).then().statusCode(400);
        }
        for (String policy : List.of("true", "[]", "{\"enabled\":\"true\",\"days\":7}", "{\"enabled\":1,\"days\":7}",
                "{\"enabled\":true,\"days\":7,\"allowPermanentDelete\":\"yes\"}",
                "{\"enabled\":false,\"days\":\"7\"}")) {
            given().contentType("application/json")
                    .body("{\"properties\":{\"deleteRetentionPolicy\":" + policy + "}}")
                    .put(SERVICE_PATH + API).then().statusCode(400);
        }
        given().get(SERVICE_PATH + API).then().statusCode(200)
                .body("properties.deleteRetentionPolicy.enabled", equalTo(true))
                .body("properties.deleteRetentionPolicy.days", equalTo(7));
        given().body("<StorageServiceProperties><DeleteRetentionPolicy><Days>7</Days></DeleteRetentionPolicy>"
                + "</StorageServiceProperties>").put(SERVICE_PROPERTIES).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlDocument");
        given().body("<StorageServiceProperties><DeleteRetentionPolicy><Enabled>on</Enabled></DeleteRetentionPolicy>"
                + "</StorageServiceProperties>").put(SERVICE_PROPERTIES).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlNodeValue");

        put("one");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", "false");
        given().put(BLOB + "?comp=undelete").then().statusCode(200);
        given().get(BLOB).then().statusCode(200).body(equalTo("one"));
    }

    @Test
    void aDeletedContainerTakesItsSoftDeletedBlobsAlong() {
        softDelete();
        put("one");
        put("two");
        given().delete(BLOB).then().statusCode(202);
        given().delete("/softsa/docs?restype=container").then().statusCode(202);
        given().put("/softsa/docs?restype=container").then().statusCode(201);

        assertEquals(List.of(), list("snapshots,deleted"));
        given().put(BLOB + "?comp=undelete").then().statusCode(404);
    }

    @Test
    void theDataPlaneSetsThePolicyToo() {
        given().get(SERVICE_PROPERTIES).then().statusCode(200).body(not(containsString("DeleteRetentionPolicy")));
        String body = "<StorageServiceProperties><DeleteRetentionPolicy><Enabled>True</Enabled><Days>%s</Days>"
                + "</DeleteRetentionPolicy></StorageServiceProperties>";
        given().body(body.formatted("400")).put(SERVICE_PROPERTIES).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlNodeValue");
        given().body(body.formatted("2")).put(SERVICE_PROPERTIES).then().statusCode(202);
        given().get(SERVICE_PROPERTIES).then().statusCode(200)
                .body("StorageServiceProperties.DeleteRetentionPolicy.Enabled", equalTo("true"))
                .body("StorageServiceProperties.DeleteRetentionPolicy.Days", equalTo("2"));
        put("one");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", "false");

        given().body("<StorageServiceProperties><DeleteRetentionPolicy><Enabled>false</Enabled></DeleteRetentionPolicy>"
                + "</StorageServiceProperties>").put(SERVICE_PROPERTIES).then().statusCode(202);
        undelete();
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", nullValue());
        assertEquals(List.of(), list("deleted"));
    }

    @Test
    void thePolicyComesBackAtStartupAndGoesWithTheAccount() {
        given().contentType("application/json")
                .body("{\"properties\":{\"deleteRetentionPolicy\":{\"enabled\":true,\"days\":0}}}")
                .put(SERVICE_PATH + API).then().statusCode(400);
        softDelete();
        blobHandler.removeServiceProperties("softsa");
        accounts.restoreHierarchicalNamespaces(null);
        put("one");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", "false");

        given().delete(ACCOUNT_PATH + API).then().statusCode(200);
        createAccount("{}");
        assertEquals(List.of(), list("deleted"));
        put("two");
        given().delete(BLOB).then().statusCode(202).header("x-ms-delete-type-permanent", nullValue());
    }

    @Test
    void theDataLakeEndpointIsClosedWithoutAHierarchicalNamespaceAndUnaffectedWithOne() {
        softDelete();
        put("one");
        String host = "softsa.dfs.core.windows.net";
        given().header("Host", host).delete("/docs/a.txt").then().statusCode(409)
                .header("x-ms-error-code", "EndpointUnsupportedAccountFeatures");

        given().delete(ACCOUNT_PATH + API).then().statusCode(200);
        createAccount("{\"isHnsEnabled\":true}");
        softDelete();
        put("one");
        given().header("Host", host).head("/docs/a.txt").then().statusCode(200);
        given().delete(BLOB).then().statusCode(202);
        assertEquals(List.of(), list("deleted"));
        given().put(BLOB + "?comp=undelete").then().statusCode(501);
    }
}
