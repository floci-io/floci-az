package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;

/**
 * {@code parity-overrides.strict-storage-access} on the Data Lake host. Probed against public
 * hierarchical-namespace accounts on 2026-12-12, at levels {@code blob} and {@code container}: Azure refuses an
 * anonymous {@code checkAccess} on a public path and on the root, serves {@code getAccessControl} and
 * {@code getStatus} on a path and on the root at both levels, serves List Paths and the filesystem HEAD at
 * {@code container} only, and answers the root plain HEAD with 400 InvalidUri at both levels (floci-io/floci-az#955).
 * The refusal of the other filesystem requests is an emulator choice that was not probed.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictAnonymousDataLakeTest {

    private static final String CONTAINER_LEVEL = "anon-dfs-c";
    private static final String BLOB_LEVEL = "anon-dfs-b";
    private static final String DFS_HOST = ACCOUNT + ".dfs.core.windows.net";
    private static final String BLOB_HOST = ACCOUNT + ".blob.core.windows.net";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        String token = tokenFor("https://storage.azure.com");
        createPublicContainerWithBlob(token, CONTAINER_LEVEL, "container");
        createPublicContainerWithBlob(token, BLOB_LEVEL, "blob");
    }

    private static void createPublicContainerWithBlob(String token, String container, String level) {
        given().auth().oauth2(token).header("x-ms-blob-public-access", level)
                .put("/" + ACCOUNT + "/" + container + "?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/" + container + "/a.txt").then().statusCode(201);
    }

    @Test
    void anAnonymousCallerCannotCheckAccessOnAPublicPath() {
        given().header("Host", DFS_HOST).head("/" + CONTAINER_LEVEL + "/a.txt?action=checkAccess&fsAction=r--")
                .then().statusCode(401).header("x-ms-error-code", "NoAuthenticationInformation");
        given().header("Host", DFS_HOST).head("/" + BLOB_LEVEL + "/a.txt?action=checkAccess&fsAction=r--")
                .then().statusCode(401);
        given().header("Host", DFS_HOST).head("/" + CONTAINER_LEVEL + "/?action=checkAccess&fsAction=r--")
                .then().statusCode(401);
    }

    @Test
    void anAnonymousCallerReadsTheAccessControlOfAPublicPath() {
        given().header("Host", DFS_HOST).head("/" + BLOB_LEVEL + "/a.txt?action=getAccessControl")
                .then().statusCode(200).header("x-ms-acl", notNullValue()).header("x-ms-owner", notNullValue())
                .header("x-ms-group", notNullValue());
    }

    @Test
    void checkAccessOnTheBlobHostIsStillAPlainPropertiesRead() {
        given().header("Host", BLOB_HOST).head("/" + BLOB_LEVEL + "/a.txt?action=checkAccess").then().statusCode(200);
    }

    @Test
    void thePathStyleAddressAnswersAnAnonymousCallerAsTheDataLakeHost() {
        String account = "/" + ACCOUNT + "/";
        given().head(account + CONTAINER_LEVEL + "/a.txt?action=checkAccess&fsAction=r--")
                .then().statusCode(401).header("x-ms-error-code", "NoAuthenticationInformation");
        given().head(account + BLOB_LEVEL + "/?action=getStatus").then().statusCode(200);
        given().get(account + CONTAINER_LEVEL + "?resource=filesystem&recursive=false")
                .then().statusCode(200).body(containsString("a.txt"));
        given().get(account + BLOB_LEVEL + "?resource=filesystem&recursive=false").then().statusCode(401);
        given().put(account + CONTAINER_LEVEL + "/new.txt?resource=file").then().statusCode(401);
        given().header("x-ms-rename-source", "/" + CONTAINER_LEVEL + "/a.txt").put(account + CONTAINER_LEVEL + "/b.txt")
                .then().statusCode(401);
    }

    @Test
    void anAnonymousCallerListsPathsAndReadsTheFilesystemAtContainerLevel() {
        given().header("Host", DFS_HOST).get("/" + CONTAINER_LEVEL + "?resource=filesystem&recursive=false")
                .then().statusCode(200).body(containsString("a.txt"));
        given().header("Host", DFS_HOST).head("/" + CONTAINER_LEVEL + "?resource=filesystem").then().statusCode(200);
    }

    @Test
    void anAnonymousCallerReadsTheRootStatusAndAccessControlAtBothLevels() {
        for (String container : new String[] {CONTAINER_LEVEL, BLOB_LEVEL}) {
            given().header("Host", DFS_HOST).head("/" + container + "/?action=getAccessControl")
                    .then().statusCode(200).header("x-ms-acl", notNullValue());
            given().header("Host", DFS_HOST).head("/" + container + "/?action=getStatus").then().statusCode(200);
        }
    }

    @Test
    void theRootStatusReadIsScopedToTheDataLakeHost() {
        given().header("Host", BLOB_HOST).head("/" + BLOB_LEVEL + "/?action=getStatus").then().statusCode(401);
    }

    @Test
    void theRootPlainHeadIsAnInvalidUriToAnAnonymousCallerAtBothLevels() {
        for (String container : new String[] {CONTAINER_LEVEL, BLOB_LEVEL}) {
            given().header("Host", DFS_HOST).head("/" + container + "/")
                    .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        }
    }

    @Test
    void theFilesystemListAndPropertiesStayClosedToAnAnonymousCallerAtBlobLevel() {
        given().header("Host", DFS_HOST).get("/" + BLOB_LEVEL + "?resource=filesystem&recursive=false")
                .then().statusCode(401);
        given().header("Host", DFS_HOST).head("/" + BLOB_LEVEL + "?resource=filesystem").then().statusCode(401);
    }

    @Test
    void onlyTheKnownFilesystemReadsAreOpenAtContainerLevel() {
        given().header("Host", DFS_HOST).get("/" + CONTAINER_LEVEL + "?resource=filesystem&comp=list")
                .then().statusCode(401);
        given().header("Host", DFS_HOST).head("/" + CONTAINER_LEVEL + "?resource=filesystem&action=getAccessControl")
                .then().statusCode(401);
        given().header("Host", DFS_HOST).put("/" + CONTAINER_LEVEL + "/new-dir?resource=directory")
                .then().statusCode(401);
        given().header("Host", DFS_HOST).get("/" + CONTAINER_LEVEL + "/?action=getAccessControl")
                .then().statusCode(401);
    }
}
