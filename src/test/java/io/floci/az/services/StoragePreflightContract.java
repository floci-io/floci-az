package io.floci.az.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * A browser's CORS preflight is an anonymous {@code OPTIONS} with {@code Origin} and
 * {@code Access-Control-Request-Method}. Azure never authenticates it, so the storage access gates must not see it:
 * the Vert.x CORS filter answers it before routing. Run with and without {@code strict-storage-access} by the two
 * subclasses, so a gate that starts refusing a preflight fails here.
 */
abstract class StoragePreflightContract {

    static final String ORIGIN = "https://spa.example";
    static final String BLOB = "/" + ACCOUNT + "/cors-pub/a.txt";
    static final String QUEUE = "/" + ACCOUNT + "-queue/cors-q";
    static final String TABLE = "/" + ACCOUNT + "-table/corst";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).header("x-ms-blob-public-access", "container")
                .put("/" + ACCOUNT + "/cors-pub?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob")
                .body("x".getBytes()).put(BLOB).then().statusCode(201);
        given().auth().oauth2(token).put(QUEUE).then().statusCode(201);
        given().auth().oauth2(token).contentType("application/json").body("{\"TableName\":\"corst\"}")
                .post("/" + ACCOUNT + "-table/Tables").then().statusCode(201);
    }

    @Test
    void aPreflightToABlobIsAnswered() {
        preflight(BLOB, "PUT");
        preflight(BLOB, "GET");
        preflight(BLOB, "DELETE");
    }

    @Test
    void aPreflightToAContainerIsAnswered() {
        preflight("/" + ACCOUNT + "/cors-pub?restype=container&comp=list", "GET");
        preflight("/" + ACCOUNT + "/cors-pub?restype=container", "PUT");
    }

    @Test
    void aPreflightToQueueMessagesIsAnswered() {
        preflight(QUEUE + "/messages", "POST");
        preflight(QUEUE + "/messages", "GET");
    }

    @Test
    void aPreflightToATableEntityIsAnswered() {
        preflight(TABLE + "(PartitionKey='p',RowKey='r')", "PUT");
        preflight(TABLE + "(PartitionKey='p',RowKey='r')", "DELETE");
        preflight(TABLE, "POST");
    }

    @Test
    void anAnonymousReadOfAPublicBlobCarriesTheAllowOrigin() {
        given().header("Origin", ORIGIN).get(BLOB).then().statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN));
        given().header("Origin", ORIGIN).get("/" + ACCOUNT + "/cors-pub?restype=container&comp=list")
                .then().statusCode(200).header("Access-Control-Allow-Origin", equalTo(ORIGIN));
    }

    static void preflight(String path, String method) {
        given().header("Origin", ORIGIN)
                .header("Access-Control-Request-Method", method)
                .header("Access-Control-Request-Headers", "x-ms-version,x-ms-blob-type,authorization")
                .options(path)
                .then().statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN))
                .header("Access-Control-Allow-Methods", containsString(method))
                .header("Access-Control-Allow-Headers", notNullValue())
                .body(equalTo(""));
    }
}
