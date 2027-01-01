package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;

/** Data Lake operations sent to {@code /{account}/{filesystem}}, whose host names no service. */
@QuarkusTest
class BlobDataLakePathStyleTest {

    private static final String FILESYSTEM = "/devstoreaccount1/lake";
    private static final String DFS_HOST = "devstoreaccount1.dfs.core.windows.net";

    @BeforeEach
    void createFilesystem() {
        given().post("/_admin/reset").then().statusCode(204);
        given().put(FILESYSTEM + "?resource=filesystem").then().statusCode(201);
    }

    @Test
    void filesystemOperationsAnswer() {
        given().head(FILESYSTEM + "?resource=filesystem").then().statusCode(200)
                .header("x-ms-properties", notNullValue());
        given().get(FILESYSTEM + "?restype=container").then().statusCode(200);
        given().put(FILESYSTEM + "?resource=filesystem").then().statusCode(409)
                .contentType("application/json").body("error.code", equalTo("FilesystemAlreadyExists"));
        given().delete(FILESYSTEM + "?resource=filesystem").then().statusCode(202);
        given().get(FILESYSTEM + "?resource=filesystem&recursive=true").then().statusCode(404)
                .contentType("application/json").body("error.code", equalTo("FilesystemNotFound"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dir/file.txt", "messages/file.txt", "messages"})
    void aFileIsWrittenListedReadAndDeleted(String path) {
        String file = FILESYSTEM + "/" + path;
        given().put(file + "?resource=file").then().statusCode(201);
        given().contentType("application/octet-stream").body("hello".getBytes(StandardCharsets.UTF_8))
                .patch(file + "?action=append&position=0").then().statusCode(202);
        given().patch(file + "?action=flush&position=5").then().statusCode(200);

        given().get(FILESYSTEM + "?resource=filesystem&recursive=true").then().statusCode(200)
                .body("paths.name", hasItem(path));
        given().head(file + "?action=getStatus").then().statusCode(200).header("x-ms-resource-type", "file");
        given().header("Host", DFS_HOST).get("/lake/" + path)
                .then().statusCode(200).body(equalTo("hello"));

        given().delete(file + "?recursive=false").then().statusCode(202);
        given().head(file + "?action=getStatus").then().statusCode(404)
                .header("x-ms-error-code", "PathNotFound");
    }

    @Test
    void aDirectoryIsRenamedAndDeletedWithItsContent() {
        given().put(FILESYSTEM + "/old/file.txt?resource=file").then().statusCode(201);
        given().header("x-ms-rename-source", "/lake/old").put(FILESYSTEM + "/new?mode=legacy")
                .then().statusCode(201);
        given().get(FILESYSTEM + "?resource=filesystem&recursive=true").then().statusCode(200)
                .body("paths.name", contains("new", "new/file.txt"));

        given().delete(FILESYSTEM + "/new?recursive=true").then().statusCode(202);
        given().get(FILESYSTEM + "/new/file.txt").then().statusCode(404);
    }

    @Test
    void accessControlAndLeasesAnswer() {
        String file = FILESYSTEM + "/file.txt";
        given().put(file + "?resource=file").then().statusCode(201);
        given().header("x-ms-permissions", "0700").patch(file + "?action=setAccessControl").then().statusCode(200);
        given().head(file + "?action=getAccessControl").then().statusCode(200)
                .header("x-ms-permissions", "rwx------");
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .header("x-ms-proposed-lease-id", "6ba7b810-9dad-11d1-80b4-00c04fd430c8")
                .post(file).then().statusCode(201).header("x-ms-lease-id", notNullValue());
    }

    @Test
    void blobRequestsKeepTheBlobApi() {
        String blob = FILESYSTEM + "/blob.txt";
        given().header("x-ms-blob-type", "BlockBlob").contentType("text/plain").body("data").put(blob)
                .then().statusCode(201);

        given().get(blob + "?action=download").then().statusCode(200).header("x-ms-blob-type", "BlockBlob")
                .body(equalTo("data"));
        given().get(FILESYSTEM + "?restype=container&comp=list&resource=filesystem").then().statusCode(200)
                .body(containsString("<EnumerationResults"));
        given().get(FILESYSTEM + "/missing.txt").then().statusCode(404).header("x-ms-error-code", "BlobNotFound");
        given().delete(blob).then().statusCode(202);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "directory"})
    void aBlobUploadKeepsItsBodyWhateverItsResourceParameterSays(String resource) {
        String blob = FILESYSTEM + "/upload.txt";
        given().header("x-ms-blob-type", "BlockBlob").contentType("text/plain").body("data")
                .put(blob + "?resource=" + resource).then().statusCode(201);

        given().get(blob).then().statusCode(200).body(equalTo("data"));
    }

    @Test
    void aDeleteThatSelectsSnapshotsKeepsTheLiveBlob() {
        String blob = putBlob("blob.txt");
        String first = given().put(blob + "?comp=snapshot").then().statusCode(201).extract().header("x-ms-snapshot");
        given().delete(blob + "?recursive=true&snapshot=" + first).then().statusCode(202);
        given().get(blob + "?snapshot=" + first).then().statusCode(404);
        given().get(blob).then().statusCode(200).body(equalTo("blob.txt"));

        String second = given().put(blob + "?comp=snapshot").then().statusCode(201).extract().header("x-ms-snapshot");
        given().header("x-ms-delete-snapshots", "only").delete(blob + "?recursive=true").then().statusCode(202);
        given().get(blob + "?snapshot=" + second).then().statusCode(404);
        given().get(blob).then().statusCode(200).body(equalTo("blob.txt"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingAFileKeepsTheBlobsStoredUnderItsName(boolean recursive) {
        String file = putBlob("a");
        String under = putBlob("a/b");

        given().delete(file + "?recursive=" + recursive).then().statusCode(202);

        given().head(file + "?action=getStatus").then().statusCode(200).header("x-ms-resource-type", "directory");
        given().get(under).then().statusCode(200).body(equalTo("a/b"));
    }

    @Test
    void renamingAFileKeepsTheBlobsStoredUnderEitherName() {
        putBlob("a");
        String underSource = putBlob("a/b");
        String destination = putBlob("c");
        String underDestination = putBlob("c/d");

        given().header("x-ms-rename-source", "/lake/a").put(destination).then().statusCode(201);

        given().get(destination).then().statusCode(200).body(equalTo("a"));
        given().get(underSource).then().statusCode(200).body(equalTo("a/b"));
        given().get(underDestination).then().statusCode(200).body(equalTo("c/d"));
        given().get(FILESYSTEM + "/c/b").then().statusCode(404);
    }

    @Test
    void propertiesAreSetWithPatch() {
        String file = FILESYSTEM + "/file.txt";
        given().put(file + "?resource=file").then().statusCode(201);

        given().header("x-ms-properties", "k=ZmlsZQ==").patch(file + "?action=setProperties").then().statusCode(200);
        given().header("Host", DFS_HOST).head("/lake/file.txt").then().statusCode(200)
                .header("x-ms-properties", "k=ZmlsZQ==");

        given().header("x-ms-properties", "k=bGFrZQ==").patch(FILESYSTEM + "?resource=filesystem")
                .then().statusCode(200);
        given().head(FILESYSTEM + "?resource=filesystem").then().statusCode(200)
                .header("x-ms-properties", "k=bGFrZQ==");

        given().header("x-ms-properties", "k=cm9vdA==").patch(FILESYSTEM + "/?action=setProperties")
                .then().statusCode(200);
    }

    private static String putBlob(String path) {
        String blob = FILESYSTEM + "/" + path;
        given().header("x-ms-blob-type", "BlockBlob").contentType("text/plain").body(path).put(blob)
                .then().statusCode(201);
        return blob;
    }
}
