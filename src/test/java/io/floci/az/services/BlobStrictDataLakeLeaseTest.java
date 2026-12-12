package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.accountSas;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * Data Lake Lease Path takes the SAS permissions of Lease Blob: Write ({@code w}) for every action, and Write or
 * Delete ({@code d}) for a break.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictDataLakeLeaseTest {

    private static final String DFS_HOST = ACCOUNT + ".dfs.core.windows.net";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void aDeleteOnlySasBreaksAPathLeaseButCannotAcquireOne() {
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).put("/" + ACCOUNT + "/dl-lease?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/dl-lease/f.txt").then().statusCode(201);

        given().queryParams(accountSas("b", "o", "d").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .post("/dl-lease/f.txt").then().statusCode(403)
                .body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("b", "o", "w").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .post("/dl-lease/f.txt").then().statusCode(201);
        given().queryParams(accountSas("b", "o", "r").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "break").post("/dl-lease/f.txt").then().statusCode(403)
                .body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("b", "o", "d").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "break").post("/dl-lease/f.txt").then().statusCode(202);
    }

    @Test
    void aDeleteOnlySasBreaksAPathLeaseOnlyFromVersion20170729() {
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).put("/" + ACCOUNT + "/dl-oldbreak?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/dl-oldbreak/f.txt").then().statusCode(201);
        given().queryParams(accountSas("b", "o", "w").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .post("/dl-oldbreak/f.txt").then().statusCode(201);

        given().queryParams(accountSas("b", "o", "d").version("2016-05-31").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "break").post("/dl-oldbreak/f.txt").then().statusCode(403)
                .body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("b", "o", "w").version("2016-05-31").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "break").post("/dl-oldbreak/f.txt").then().statusCode(202);
        given().queryParams(accountSas("b", "o", "d").version("2017-07-29").query()).header("Host", DFS_HOST)
                .header("x-ms-lease-action", "break").post("/dl-oldbreak/f.txt").then().statusCode(202);
    }
}
