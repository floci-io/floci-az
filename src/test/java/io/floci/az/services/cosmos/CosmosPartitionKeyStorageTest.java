package io.floci.az.services.cosmos;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;

/**
 * An item is its id and its whole partition key: every value, typed, with numbers compared by value. Learn,
 * "Hierarchical partition keys in Azure Cosmos DB": a point operation names an item by its id and every value of its
 * partition key, so the same id in two logical partitions is two items.
 */
@QuarkusTest
class CosmosPartitionKeyStorageTest {
    private static final String BASE = "/pkstorage-cosmos/dbs/db";
    private static final String TREE = BASE + "/colls/tree/docs";
    private static final String FLAT = BASE + "/colls/flat/docs";

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"db\"}")
                .post("/pkstorage-cosmos/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"tree\",\"partitionKey\":{\"paths\":[\"/tenant\",\"/device\"],"
                        + "\"kind\":\"MultiHash\",\"version\":2}}")
                .post(BASE + "/colls").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"flat\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}")
                .post(BASE + "/colls").then().statusCode(201);
    }

    @Test
    void upsertsOfOneIdUnderDifferentSecondValuesAreTwoItems() {
        upsert(TREE, "[\"t\",\"d1\"]", "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\"}").statusCode(201);
        upsert(TREE, "[\"t\",\"d2\"]", "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\"}").statusCode(201);

        devices().body("Documents.device", containsInAnyOrder("d1", "d2"));
        read(TREE, "[\"t\",\"d1\"]", "m").statusCode(200).body("device", is("d1"));
    }

    @Test
    void createInAnotherSecondValueIsNotAConflict() {
        createD1();
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"t\",\"d2\"]")
                .body("{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\"}")
                .post(TREE).then().statusCode(201);

        devices().body("Documents.device", containsInAnyOrder("d1", "d2"));
    }

    @Test
    void replaceInAPartitionWithoutTheItemIsNotFound() {
        createD1();
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"t\",\"d2\"]")
                .body("{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\",\"v\":2}")
                .put(TREE + "/m").then().statusCode(404);

        read(TREE, "[\"t\",\"d1\"]", "m").statusCode(200).body("device", is("d1")).body("v", is(1));
    }

    @Test
    void batchReadAndDeleteStayInTheirPartition() {
        createD1();
        batch(TREE, "[\"t\",\"d2\"]", "[{\"operationType\":\"Read\",\"id\":\"m\"}]")
                .statusCode(207).body("statusCode", contains(404));
        batch(TREE, "[\"t\",\"d2\"]", "[{\"operationType\":\"Delete\",\"id\":\"m\"}]")
                .statusCode(207).body("statusCode", contains(404));

        read(TREE, "[\"t\",\"d1\"]", "m").statusCode(200).body("device", is("d1"));
    }

    @Test
    void batchUpsertsOfOneIdInTwoPartitionsAreTwoItems() {
        batch(TREE, "[\"t\",\"d1\"]", "[{\"operationType\":\"Upsert\","
                + "\"resourceBody\":{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\"}}]").statusCode(200);
        batch(TREE, "[\"t\",\"d2\"]", "[{\"operationType\":\"Upsert\","
                + "\"resourceBody\":{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\"}}]").statusCode(200)
                .body("statusCode", contains(201));

        devices().body("Documents.device", containsInAnyOrder("d1", "d2"));
    }

    @Test
    void batchWithoutAPartitionKeyIsRefused() {
        given().contentType("application/json").header("x-ms-cosmos-is-batch-request", "true")
                .body("[{\"operationType\":\"Upsert\",\"resourceBody\":{\"id\":\"m\",\"pk\":\"p\"}}]")
                .post(FLAT).then().statusCode(400);

        given().get(FLAT).then().statusCode(200).body("_count", is(0));
    }

    /**
     * A bulk request (Java executeBulkOperations, .NET AllowBulkExecution) sends no partition key header, is not
     * atomic, and names each operation's partition in its own partitionKey, as JSON text: each operation runs in its
     * partition, and one that fails leaves the others written.
     */
    @Test
    void aBulkRequestRunsEachOperationInItsOwnPartition() {
        createD1();

        bulk(TREE, true, "[{\"operationType\":\"Create\",\"partitionKey\":\"[\\\"t\\\",\\\"d1\\\"]\","
                + "\"resourceBody\":{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\"}},"
                + "{\"operationType\":\"Create\",\"partitionKey\":\"[\\\"t\\\",\\\"d2\\\"]\","
                + "\"resourceBody\":{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\",\"v\":2}},"
                + "{\"operationType\":\"Upsert\",\"partitionKey\":\"[\\\"t\\\",\\\"d3\\\"]\","
                + "\"resourceBody\":{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d3\"}},"
                + "{\"operationType\":\"Read\",\"id\":\"m\",\"partitionKey\":\"[\\\"t\\\",\\\"d1\\\"]\"}]")
                .statusCode(207).body("statusCode", contains(409, 201, 201, 200))
                .body("[3].resourceBody.device", is("d1"));

        devices().body("Documents.device", containsInAnyOrder("d1", "d2", "d3"));
        read(TREE, "[\"t\",\"d2\"]", "m").statusCode(200).body("v", is(2));
    }

    /** An operation of a bulk request that names no partition is refused on its own. */
    @Test
    void aBulkOperationWithoutAPartitionKeyIsRefusedAlone() {
        bulk(FLAT, true, "[{\"operationType\":\"Upsert\",\"resourceBody\":{\"id\":\"a\",\"pk\":\"p\"}},"
                + "{\"operationType\":\"Upsert\",\"partitionKey\":\"[\\\"p\\\"]\","
                + "\"resourceBody\":{\"id\":\"b\",\"pk\":\"p\"}}]")
                .statusCode(207).body("statusCode", contains(400, 201));

        read(FLAT, "[\"p\"]", "b").statusCode(200);
        read(FLAT, "[\"p\"]", "a").statusCode(404);
    }

    /** A non-atomic batch that does send the header runs its operations in that partition. */
    @Test
    void aBulkRequestWithAHeaderUsesItsPartition() {
        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .header("x-ms-cosmos-is-batch-request", "true")
                .header("x-ms-cosmos-batch-atomic", "false")
                .header("x-ms-cosmos-batch-continue-on-error", "true")
                .body("[{\"operationType\":\"Upsert\",\"resourceBody\":{\"id\":\"a\",\"pk\":\"p\"}}]")
                .post(FLAT).then().statusCode(200).body("statusCode", contains(201));

        read(FLAT, "[\"p\"]", "a").statusCode(200);
    }

    /** Without continue-on-error, the operations after a failed one answer 424; those before it stay written. */
    @Test
    void aBulkRequestThatStopsOnAnErrorKeepsTheEarlierWrites() {
        bulk(FLAT, false, "[{\"operationType\":\"Create\",\"partitionKey\":\"[\\\"p\\\"]\","
                + "\"resourceBody\":{\"id\":\"a\",\"pk\":\"p\"}},"
                + "{\"operationType\":\"Create\",\"partitionKey\":\"[\\\"p\\\"]\","
                + "\"resourceBody\":{\"id\":\"a\",\"pk\":\"p\"}},"
                + "{\"operationType\":\"Create\",\"partitionKey\":\"[\\\"q\\\"]\","
                + "\"resourceBody\":{\"id\":\"c\",\"pk\":\"q\"}}]")
                .statusCode(207).body("statusCode", contains(201, 409, 424));

        read(FLAT, "[\"p\"]", "a").statusCode(200);
        read(FLAT, "[\"q\"]", "c").statusCode(404);
    }

    @Test
    void aStringAndANumberAreDifferentPartitions() {
        upsert(FLAT, "[\"1\"]", "{\"id\":\"m\",\"pk\":\"1\"}").statusCode(201);
        upsert(FLAT, "[1]", "{\"id\":\"m\",\"pk\":1}").statusCode(201);

        given().get(FLAT).then().statusCode(200).body("_count", is(2));
    }

    @Test
    void aBooleanAndItsTextAreDifferentPartitions() {
        upsert(FLAT, "[true]", "{\"id\":\"m\",\"pk\":true}").statusCode(201);
        upsert(FLAT, "[\"true\"]", "{\"id\":\"m\",\"pk\":\"true\"}").statusCode(201);

        given().get(FLAT).then().statusCode(200).body("_count", is(2));
    }

    @Test
    void emptyTextNullAndUndefinedAreDifferentPartitions() {
        upsert(FLAT, "[\"\"]", "{\"id\":\"m\",\"pk\":\"\"}").statusCode(201);
        upsert(FLAT, "[null]", "{\"id\":\"m\",\"pk\":null}").statusCode(201);
        upsert(FLAT, "[{}]", "{\"id\":\"m\"}").statusCode(201);

        given().get(FLAT).then().statusCode(200).body("_count", is(3));
    }

    @Test
    void oneNumberSpelledTwoWaysIsOneItem() {
        upsert(FLAT, "[1]", "{\"id\":\"m\",\"pk\":1,\"v\":1}").statusCode(201);
        upsert(FLAT, "[1.0]", "{\"id\":\"m\",\"pk\":1.0,\"v\":2}").statusCode(201);

        given().get(FLAT).then().statusCode(200).body("_count", is(1));
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[1.0]")
                .body("{\"id\":\"m\",\"pk\":1,\"v\":3}")
                .put(FLAT + "/m").then().statusCode(200);
        read(FLAT, "[100e-2]", "m").statusCode(200).body("v", is(3));
    }

    @Test
    void anItemWithoutThePartitionKeyPathIsInTheUndefinedPartition() {
        given().contentType("application/json").body("{\"id\":\"m\"}").post(FLAT).then().statusCode(201);

        read(FLAT, "[{}]", "m").statusCode(200);
        read(FLAT, "[null]", "m").statusCode(404);
    }

    /** A container whose definition names no partition key path keeps all its items in one partition. */
    @Test
    void aContainerWithoutAPartitionKeyPathKeepsItsItemsTogether() {
        given().contentType("application/json").body("{\"id\":\"single\",\"partitionKey\":{\"kind\":\"Hash\"}}")
                .post(BASE + "/colls").then().statusCode(201);
        String docs = BASE + "/colls/single/docs";
        given().contentType("application/json").body("{\"id\":\"a\"}").post(docs).then().statusCode(201);
        given().contentType("application/json").header("x-ms-cosmos-is-batch-request", "true")
                .body("[{\"operationType\":\"Upsert\",\"resourceBody\":{\"id\":\"b\"}},"
                        + "{\"operationType\":\"Read\",\"id\":\"a\"}]")
                .post(docs).then().statusCode(200).body("statusCode", contains(201, 200));

        given().get(docs + "/a").then().statusCode(200);
        given().get(docs).then().statusCode(200).body("_count", is(2));
    }

    /** A partition key value is a JSON scalar; an object at the path cannot name a partition. */
    @Test
    void anObjectAtThePartitionKeyPathIsRefused() {
        given().contentType("application/json").body("{\"id\":\"m\",\"pk\":{\"x\":1}}")
                .post(FLAT).then().statusCode(400);

        given().get(FLAT).then().statusCode(200).body("_count", is(0));
    }

    /**
     * A batch write is checked against the document it stores: in a container partitioned on {@code /id}, a create
     * stores a number id as a string, one without an id gets a new one, and a replace takes the operation's id.
     */
    @Test
    void aBatchWriteIsCheckedAgainstTheDocumentItStores() {
        given().contentType("application/json")
                .body("{\"id\":\"byid\",\"partitionKey\":{\"paths\":[\"/id\"],\"kind\":\"Hash\"}}")
                .post(BASE + "/colls").then().statusCode(201);
        String docs = BASE + "/colls/byid/docs";
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"x\"]")
                .body("{\"id\":\"x\",\"v\":1}").post(docs).then().statusCode(201);

        batch(docs, "[5]", "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":5}}]")
                .statusCode(207).body("statusCode", contains(400));
        batch(docs, "[{}]", "[{\"operationType\":\"Create\",\"resourceBody\":{\"v\":2}}]")
                .statusCode(207).body("statusCode", contains(400));
        batch(docs, "[\"y\"]", "[{\"operationType\":\"Replace\",\"id\":\"x\",\"resourceBody\":{\"id\":\"y\",\"v\":3}}]")
                .statusCode(207).body("statusCode", contains(400));

        given().get(docs).then().statusCode(200).body("_count", is(1));
        read(docs, "[\"x\"]", "x").statusCode(200).body("v", is(1));
    }

    @Test
    void aBatchCreateWithoutAnIdGetsANewOne() {
        batch(FLAT, "[\"p\"]", "[{\"operationType\":\"Create\",\"resourceBody\":{\"pk\":\"p\"}}]")
                .statusCode(200).body("[0].statusCode", is(201))
                .body("[0].resourceBody.id", matchesPattern("[0-9a-f-]{36}"));
    }

    private void createD1() {
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"t\",\"d1\"]")
                .body("{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\",\"v\":1}")
                .post(TREE).then().statusCode(201);
    }

    private static ValidatableResponse upsert(String docs, String partition, String body) {
        return given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", partition)
                .header("x-ms-documentdb-is-upsert", "True")
                .body(body).post(docs).then();
    }

    private static ValidatableResponse read(String docs, String partition, String id) {
        return given().header("x-ms-documentdb-partitionkey", partition).get(docs + "/" + id).then();
    }

    private static ValidatableResponse batch(String docs, String partition, String operations) {
        return given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", partition)
                .header("x-ms-cosmos-is-batch-request", "true")
                .body(operations).post(docs).then();
    }

    private static ValidatableResponse bulk(String docs, boolean continueOnError, String operations) {
        return given().contentType("application/json")
                .header("x-ms-cosmos-is-batch-request", "true")
                .header("x-ms-cosmos-batch-atomic", "false")
                .header("x-ms-cosmos-batch-continue-on-error", String.valueOf(continueOnError))
                .body(operations).post(docs).then();
    }

    private static ValidatableResponse devices() {
        return given().get(TREE).then().statusCode(200);
    }
}
