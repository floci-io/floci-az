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
import static org.hamcrest.Matchers.startsWith;

/**
 * {@code parity-overrides.strict-storage-access}: in a container with a public access level an anonymous caller
 * reads a blob's metadata and its committed block list, as Learn's Get Blob Metadata and Get Block List pages allow,
 * and nothing else below the blob.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictAnonymousReadTest {

    private static final String BLOB = "/" + ACCOUNT + "/anon-read/a.txt";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).header("x-ms-blob-public-access", "blob")
                .put("/" + ACCOUNT + "/anon-read?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").header("x-ms-meta-color", "blue")
                .body("x".getBytes()).put(BLOB).then().statusCode(201);
    }

    @Test
    void anAnonymousCallerReadsTheMetadataOfAPublicBlob() {
        given().get(BLOB + "?comp=metadata").then().statusCode(200).header("x-ms-meta-color", "blue");
        given().head(BLOB + "?comp=metadata").then().statusCode(200);
    }

    @Test
    void anAnonymousCallerReadsOnlyTheCommittedBlockList() {
        given().get(BLOB + "?comp=blocklist").then().statusCode(200);
        given().get(BLOB + "?comp=blocklist&blocklisttype=committed").then().statusCode(200);
        given().get(BLOB + "?comp=blocklist&blocklisttype=all").then().statusCode(401)
                .header("WWW-Authenticate", startsWith("Bearer authorization_uri="))
                .body(containsString("NoAuthenticationInformation"));
        given().get(BLOB + "?comp=tags").then().statusCode(401)
                .header("WWW-Authenticate", startsWith("Bearer authorization_uri="))
                .body(containsString("NoAuthenticationInformation"));
    }
}
