package io.floci.az.services;

import io.floci.az.core.StoredObject;
import io.floci.az.services.table.TableServiceHandler;
import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
public class TableServiceTest {

    private static final String ACCOUNT = "devstoreaccount1-table";

    @Inject
    TableServiceHandler tables;

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void getTableServicePropertiesReturnsXml() {
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body(containsString("<StorageServiceProperties>"))
            .body(containsString("<Logging>"))
            .body(containsString("<HourMetrics>"))
            .body(containsString("<MinuteMetrics>"))
            .body(not(containsString("\"value\"")));
    }

    @Test
    void setTableServicePropertiesIsAccepted() {
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties><Logging><Version>1.0</Version></Logging></StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(202);
    }

    @Test
    void postTableServicePropertiesIsNotImplemented() {
        given()
            .when().post("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(501);
    }

    @Test
    void listTablesStillReturnsJson() {
        given()
            .contentType("application/json")
            .body("{\"TableName\":\"mytable\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(201);

        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/json"))
            .body("value.TableName", hasItem("mytable"));
    }

    @Test
    void creatingATableHonoursPrefer() {
        given()
            .contentType("application/json")
            .header("Prefer", "return-no-content")
            .body("{\"TableName\":\"Quiet\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(204)
            .header("Preference-Applied", "return-no-content");
        given()
            .contentType("application/json")
            .header("Prefer", "return-content")
            .body("{\"TableName\":\"Loud\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(201)
            .header("Preference-Applied", "return-content")
            .body("TableName", equalTo("Loud"));
        given()
            .when().get("/{account}/Tables('Quiet')", ACCOUNT)
            .then().statusCode(200).body("TableName", equalTo("Quiet"));
    }

    @Test
    void queryingOneTableAnswersItOrNotFound() {
        given()
            .when().get("/{account}/Tables('NotYet')", ACCOUNT)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "ResourceNotFound")
            .body("'odata.error'.code", equalTo("ResourceNotFound"));

        createTable("AuditEvents");
        createTable("Other");

        given()
            .when().get("/{account}/Tables('AuditEvents')", ACCOUNT)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/json"))
            .body("TableName", equalTo("AuditEvents"))
            .body("value", nullValue());
        // Table names are case-insensitive when used, and keep the spelling they were created with.
        given()
            .when().get("/{account}/Tables('auditevents')", ACCOUNT)
            .then()
            .statusCode(200)
            .body("TableName", equalTo("AuditEvents"));
        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(200)
            .body("value.TableName", hasItems("AuditEvents", "Other"));
    }

    // The JSON error path carries the same crash class: the Azure SDK for C++ calls json::parse on the
    // body whenever content-type contains "json", also without an empty-buffer guard.
    @Test
    void headOnUnsupportedTableOperationOmitsContentType() {
        given()
            .when().head("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(501)
            .header("Content-Type", nullValue())
            .header("x-ms-error-code", "NotImplemented");
    }

    // GET is allowed a body, so the JSON error document and its content type must survive.
    @Test
    void getMissingEntityStillReturnsErrorBody() {
        given()
            .when().get("/{account}/no-such-table(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then()
            .statusCode(404)
            .contentType(containsString("json"))
            .body(containsString("TableNotFound"));
    }

    @Test
    void aBadEntityOnAMissingTableIsStillTableNotFound() {
        insertEntity("NeverCreated", "{\"PartitionKey\":\"p\"}")
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        insertEntity("NeverCreated", "not json")
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        given()
            .contentType("application/json")
            .body("not json")
            .when().put("/{account}/NeverCreated(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "not json", "", "null", "[]", "{\"TableName\":\"Junk\"} x",
        "{\"TableName\":\"Junk\"}{}"})
    void aCreateTableBodyThatCannotBeReadIsInvalidInputAndCreatesNothing(String body) {
        assertInvalidInput(given()
            .contentType("application/json")
            .body(body)
            .when().post("/{account}/Tables", ACCOUNT));

        assertNoTables();
    }

    @Test
    void aCreateTableWithoutABodyIsInvalidInput() {
        assertInvalidInput(given().when().post("/{account}/Tables", ACCOUNT));

        assertNoTables();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"TableName\":null}"})
    void aCreateTableWithoutATableNameNeedsAValueAndCreatesNothing(String body) {
        assertPropertiesNeedValue(given()
            .contentType("application/json")
            .body(body)
            .when().post("/{account}/Tables", ACCOUNT));

        assertNoTables();
    }

    // Azure answers the number with a 500; the emulator refuses it like the other bad inputs.
    @ParameterizedTest
    @ValueSource(strings = {"{\"Name\":\"x\"}", "{\"TableName\":\"Extra\",\"Name\":\"x\"}", "{\"TableName\":\"\"}",
        "{\"TableName\":5}", "{\"TableName\":{}}"})
    void aCreateTableWithAnInputItDoesNotTakeIsRefusedAndCreatesNothing(String body) {
        assertBadRequestInput(given()
            .contentType("application/json")
            .body(body)
            .when().post("/{account}/Tables", ACCOUNT));

        assertNoTables();
    }

    @Test
    void aCreateTableBodyMayHoldAnODataAnnotation() {
        given()
            .contentType("application/json")
            .body("{\"odata.type\":\"devstoreaccount1.Tables\",\"TableName\":\"Extra\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(201);

        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200).body("value.TableName", contains("Extra"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "not json", "", "null", "[]", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"} x"})
    void anInsertedEntityThatCannotBeReadIsInvalidInputAndStoresNothing(String body) {
        createTable("BadInsert");

        assertInvalidInput(insertEntity("BadInsert", body));

        assertNoEntities("BadInsert");
    }

    @Test
    void anInsertedEntityWithoutPropertiesNeedsValuesAndStoresNothing() {
        createTable("BadInsert");

        assertPropertiesNeedValue(insertEntity("BadInsert", "{}"));

        assertNoEntities("BadInsert");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"PartitionKey\":5,\"RowKey\":\"r\"}", "{\"PartitionKey\":\"p\",\"RowKey\":5}"})
    void anInsertedEntityWithANumberAsAKeyIsRefusedAndStoresNothing(String body) {
        createTable("BadInsert");

        assertBadRequestInput(insertEntity("BadInsert", body));

        assertNoEntities("BadInsert");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"PartitionKey\":\"p\"}", "{\"RowKey\":\"r\"}"})
    void anInsertedEntityThatLacksOneKeyIsRefusedAndStoresNothing(String body) {
        createTable("BadInsert");

        insertEntity("BadInsert", body)
            .then().statusCode(400).header("x-ms-error-code", "PropertiesNeedValue");

        assertNoEntities("BadInsert");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "MERGE", "PATCH"})
    void anEntityUpdateWithoutPropertiesIsAccepted(String method) {
        createTable("EmptyUpdate");
        insertEntity("EmptyUpdate", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").then().statusCode(201);

        writeEntity(method, "EmptyUpdate(PartitionKey='p',RowKey='r')", "{}").then().statusCode(204);
        writeEntity(method, "EmptyUpdate(PartitionKey='p',RowKey='absent')", "{}").then().statusCode(204);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "MERGE", "PATCH"})
    void anEntityUpdateThatCannotBeReadIsInvalidInputAndStoresNothing(String method) {
        createTable("BadUpdate");
        String etag = insertEntity("BadUpdate", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201)
            .extract().header("ETag");

        for (String body : List.of("{", "not json", "", "null", "[]")) {
            assertInvalidInput(writeEntity(method, "BadUpdate(PartitionKey='p',RowKey='r')", body));
            assertInvalidInput(writeEntity(method, "BadUpdate(PartitionKey='p',RowKey='absent')", body));
        }

        given()
            .when().get("/{account}/BadUpdate()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].'odata.etag'", equalTo(etag))
            .body("value[0].v", equalTo(1));
    }

    @Test
    void aMergeIntoAStoredEntityThatCannotBeReadIsAServerError() {
        createTable("Corrupt");
        insertEntity("Corrupt", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").then().statusCode(201);
        String key = "devstoreaccount1/corrupt/1:p_r";
        StoredObject stored = storageFactory.<StoredObject>create("table").get(key).orElseThrow();
        storageFactory.create("table").put(key, new StoredObject(stored.key(), "{".getBytes(StandardCharsets.UTF_8),
            stored.metadata(), stored.lastModified(), stored.etag()));

        writeEntity("MERGE", "Corrupt(PartitionKey='p',RowKey='r')", "{\"v\":2}").then().statusCode(500);
    }

    @Test
    void entityOperationsOnMissingTableReturnTableNotFound() {
        insertEntity("NeverCreated", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}")
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "TableNotFound")
            .contentType(containsString("odata=minimalmetadata"))
            .body("'odata.error'.code", equalTo("TableNotFound"))
            .body("'odata.error'.message.value", equalTo("The table specified does not exist."));

        given()
            .when().get("/{account}/NeverCreated()", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        given()
            .when().get("/{account}/NeverCreated(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        given()
            .contentType("application/json")
            .body("{\"v\":1}")
            .when().put("/{account}/NeverCreated(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        given()
            .contentType("application/json")
            .body("{\"v\":1}")
            .when().request("MERGE", "/{account}/NeverCreated(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        given()
            .header("If-Match", "*")
            .when().delete("/{account}/NeverCreated(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));

        // Nothing was written for the missing table, so creating it afterwards starts empty.
        createTable("NeverCreated");
        given()
            .when().get("/{account}/NeverCreated()", ACCOUNT)
            .then().statusCode(200).body("value.size()", equalTo(0));
    }

    @Test
    void entityOperationsAfterDeleteTableReturnTableNotFound() {
        createTable("Dropped");
        insertEntity("Dropped", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").then().statusCode(201);
        given()
            .when().delete("/{account}/Tables('Dropped')", ACCOUNT)
            .then().statusCode(204);

        insertEntity("Dropped", "{\"PartitionKey\":\"p\",\"RowKey\":\"r2\"}")
            .then().statusCode(404).header("x-ms-error-code", "TableNotFound");
        given()
            .when().get("/{account}/Dropped()", ACCOUNT)
            .then().statusCode(404).header("x-ms-error-code", "TableNotFound");
    }

    @Test
    void batchOnMissingTableFailsWithTableNotFound() {
        submitBatch(batchOperation("POST", "NoBatchTable", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}"))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 404 Not Found"))
            .body(containsString("TableNotFound"))
            .body(containsString("\"value\":\"0:The table specified does not exist.\""));

        createTable("NoBatchTable");
        given()
            .when().get("/{account}/NoBatchTable()", ACCOUNT)
            .then().statusCode(200).body("value.size()", equalTo(0));
    }

    @Test
    void duplicateCreateTableReturnsODataErrorEnvelope() {
        given()
            .contentType("application/json")
            .body("{\"TableName\":\"DupCreate\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .body("{\"TableName\":\"DupCreate\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "TableAlreadyExists")
            .contentType(containsString("odata=minimalmetadata"))
            .body("'odata.error'.code", equalTo("TableAlreadyExists"))
            .body("'odata.error'.message.lang", equalTo("en-US"))
            .body("'odata.error'.message.value", containsString("already exists"));
    }

    @Test
    void getMissingEntityReturnsODataErrorEnvelope() {
        given()
            .contentType("application/json")
            .body("{\"TableName\":\"EnvelopeMiss\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(201);

        given()
            .when().get("/{account}/EnvelopeMiss(PartitionKey='p',RowKey='absent')", ACCOUNT)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "ResourceNotFound")
            .contentType(containsString("odata=minimalmetadata"))
            .body("'odata.error'.code", equalTo("ResourceNotFound"))
            .body("'odata.error'.message.value", containsString("does not exist"));
    }

    @Test
    void insertExistingEntityReturnsConflictAndKeepsStoredEntity() {
        createTable("InsertDup");
        String etag = insertEntity("InsertDup", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201)
            .extract().header("ETag");

        insertEntity("InsertDup", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":2}")
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "EntityAlreadyExists")
            .contentType(containsString("odata=minimalmetadata"))
            .body("'odata.error'.code", equalTo("EntityAlreadyExists"))
            .body("'odata.error'.message.value", containsString("already exists"));

        given()
            .when().get("/{account}/InsertDup(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then()
            .statusCode(200)
            .header("ETag", etag)
            .body("v", equalTo(1));
    }

    @Test
    void concurrentInsertsOfOneKeyLetExactlyOneSucceed() throws Exception {
        createTable("InsertRace");
        int writers = 16;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            for (int round = 0; round < 10; round++) {
                String rowKey = "r" + round;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Integer>> statuses = new ArrayList<>();
                for (int writer = 0; writer < writers; writer++) {
                    String entity = "{\"PartitionKey\":\"p\",\"RowKey\":\"" + rowKey + "\",\"writer\":" + writer + "}";
                    statuses.add(pool.submit(() -> {
                        start.await();
                        return insertEntity("InsertRace", entity).statusCode();
                    }));
                }
                start.countDown();

                int created = 0;
                int conflicts = 0;
                for (Future<Integer> status : statuses) {
                    int code = status.get();
                    if (code == 201) {
                        created++;
                    } else if (code == 409) {
                        conflicts++;
                    }
                }
                assertEquals(1, created, "round " + round + " created");
                assertEquals(writers - 1, conflicts, "round " + round + " conflicts");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void upsertOfExistingEntityStillOverwrites() {
        createTable("UpsertKeep");
        insertEntity("UpsertKeep", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .body("{\"v\":2}")
            .when().put("/{account}/UpsertKeep(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .contentType("application/json")
            .body("{\"w\":3}")
            .when().request("MERGE", "/{account}/UpsertKeep(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/UpsertKeep(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then()
            .statusCode(200)
            .body("v", equalTo(2))
            .body("w", equalTo(3));
    }

    @Test
    void batchInsertOfExistingEntityRollsBackWholeChangeset() {
        createTable("BatchDup");
        insertEntity("BatchDup", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201);

        submitBatch(
                batchOperation("POST", "BatchDup", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}"),
                batchOperation("POST", "BatchDup", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":2}"))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 409 Conflict"))
            .body(containsString("EntityAlreadyExists"))
            .body(containsString("\"value\":\"1:The specified entity already exists.\""));

        given()
            .when().get("/{account}/BatchDup(PartitionKey='p',RowKey='new')", ACCOUNT)
            .then().statusCode(404);
        given()
            .when().get("/{account}/BatchDup(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(1));
    }

    @Test
    void batchUpsertOfExistingEntityStillCommits() {
        createTable("BatchUpsert");
        insertEntity("BatchUpsert", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201);

        submitBatch(
                batchOperation("POST", "BatchUpsert", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}"),
                batchOperation("PUT", "BatchUpsert(PartitionKey='p',RowKey='r')",
                        "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":2}"))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 201 Created"))
            .body(containsString("HTTP/1.1 204 No Content"))
            .body(not(containsString("HTTP/1.1 409")));

        given()
            .when().get("/{account}/BatchUpsert(PartitionKey='p',RowKey='new')", ACCOUNT)
            .then().statusCode(200);
        given()
            .when().get("/{account}/BatchUpsert(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(2));
    }

    @Test
    void batchMergeTunnelledThroughPostUpdatesTheExistingEntity() {
        createTable("PyBatch");
        insertEntity("PyBatch", "{\"PartitionKey\":\"p1\",\"RowKey\":\"r1\",\"Value\":\"hello\",\"Kept\":\"yes\"}")
            .then().statusCode(201);
        insertEntity("PyBatch", "{\"PartitionKey\":\"p1\",\"RowKey\":\"r2\",\"Value\":\"world\"}")
            .then().statusCode(201);

        // Verbatim shape of azure-data-tables 12.6.0 upsert + delete against a localhost endpoint.
        String body = "--batch_f1c1e479-22fb-48cf-b7e3-d1b8ed229d25\r\n"
            + "Content-Type: multipart/mixed; boundary=changeset_cbee0396-e319-4359-aef0-796f098c5f60\r\n"
            + "\r\n"
            + "--changeset_cbee0396-e319-4359-aef0-796f098c5f60\r\n"
            + "Content-Type: application/http\r\n"
            + "Content-Transfer-Encoding: binary\r\n"
            + "Content-ID: 0\r\n"
            + "\r\n"
            + "POST http://localhost:4577/" + ACCOUNT + "/PyBatch(PartitionKey='p1',RowKey='r1') HTTP/1.1\r\n"
            + "Content-Type: application/json\r\n"
            + "Content-Length: 168\r\n"
            + "x-ms-version: 2019-02-02\r\n"
            + "DataServiceVersion: 3.0\r\n"
            + "Accept: application/json\r\n"
            + "X-HTTP-Method: MERGE\r\n"
            + "x-ms-date: Fri, 09 Oct 2026 18:40:01 GMT\r\n"
            + "Date: Fri, 09 Oct 2026 18:40:01 GMT\r\n"
            + "\r\n"
            + "{\"PartitionKey\": \"p1\", \"PartitionKey@odata.type\": \"Edm.String\", \"RowKey\": \"r1\", "
            + "\"RowKey@odata.type\": \"Edm.String\", \"Value\": \"updated\", \"Value@odata.type\": \"Edm.String\"}\r\n"
            + "--changeset_cbee0396-e319-4359-aef0-796f098c5f60\r\n"
            + "Content-Type: application/http\r\n"
            + "Content-Transfer-Encoding: binary\r\n"
            + "Content-ID: 1\r\n"
            + "\r\n"
            + "DELETE http://localhost:4577/" + ACCOUNT + "/PyBatch(PartitionKey='p1',RowKey='r2') HTTP/1.1\r\n"
            + "x-ms-version: 2019-02-02\r\n"
            + "DataServiceVersion: 3.0\r\n"
            + "Accept: application/json;odata=minimalmetadata\r\n"
            + "If-Match: *\r\n"
            + "x-ms-date: Fri, 09 Oct 2026 18:40:01 GMT\r\n"
            + "Date: Fri, 09 Oct 2026 18:40:01 GMT\r\n"
            + "\r\n"
            + "\r\n"
            + "--changeset_cbee0396-e319-4359-aef0-796f098c5f60--\r\n"
            + "\r\n"
            + "--batch_f1c1e479-22fb-48cf-b7e3-d1b8ed229d25--\r\n";

        given()
            .contentType("multipart/mixed; boundary=batch_f1c1e479-22fb-48cf-b7e3-d1b8ed229d25")
            .body(body.getBytes(StandardCharsets.UTF_8))
            .when().post("/{account}/$batch", ACCOUNT)
            .then()
            .statusCode(202)
            .body(not(containsString("EntityAlreadyExists")))
            .body(containsString("HTTP/1.1 204 No Content"));

        given()
            .when().get("/{account}/PyBatch(PartitionKey='p1',RowKey='r1')", ACCOUNT)
            .then().statusCode(200).body("Value", equalTo("updated")).body("Kept", equalTo("yes"));
        given()
            .when().get("/{account}/PyBatch(PartitionKey='p1',RowKey='r2')", ACCOUNT)
            .then().statusCode(404);
    }

    @Test
    void mergeTunnelledThroughPostKeepsUnsentProperties() {
        createTable("PyMerge");
        insertEntity("PyMerge", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"Value\":\"old\",\"Kept\":\"yes\"}")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .header("X-HTTP-Method", "MERGE")
            .body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"Value\":\"new\"}")
            .when().post("/{account}/PyMerge(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/PyMerge(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("Value", equalTo("new")).body("Kept", equalTo("yes"));
    }

    @Test
    void anUpdateKeepsThePathKeysAndIgnoresTheBodyKeys() {
        createTable("PathKeys");
        insertEntity("PathKeys", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);

        given()
            .contentType("application/json")
            .header("If-Match", "*")
            .body("{\"PartitionKey\":\"other\",\"RowKey\":\"other\",\"v\":2}")
            .when().put("/{account}/PathKeys(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/PathKeys()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].PartitionKey", equalTo("p"))
            .body("value[0].RowKey", equalTo("r"))
            .body("value[0].v", equalTo(2));
    }

    @Test
    void aDoubledQuoteInAPathKeyNamesTheEntityWithOneQuote() {
        createTable("Quotes");
        insertEntity("Quotes", "{\"PartitionKey\":\"O'Brien\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);

        given()
            .contentType("application/json")
            .header("If-Match", "*")
            .body("{\"PartitionKey\":\"O'Brien\",\"RowKey\":\"r\",\"v\":2}")
            .when().put("/{account}/Quotes(PartitionKey='O''Brien',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/Quotes()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].PartitionKey", equalTo("O'Brien"))
            .body("value[0].v", equalTo(2));
    }

    @Test
    void anUpdateWhosePartitionKeyHoldsRowKeyTextKeepsBothPathKeys() {
        createTable("QuotedKeys");
        insertEntity("QuotedKeys", "{\"PartitionKey\":\"a,RowKey='x'\",\"RowKey\":\"r\",\"v\":1}")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .header("If-Match", "*")
            .body("{\"PartitionKey\":\"other\",\"RowKey\":\"other\",\"v\":2}")
            .when().put("/{account}/QuotedKeys(PartitionKey='a,RowKey=''x''',RowKey='r')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/QuotedKeys()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].PartitionKey", equalTo("a,RowKey='x'"))
            .body("value[0].RowKey", equalTo("r"))
            .body("value[0].v", equalTo(2));
    }

    @Test
    void anEmptyPathKeyDoesNotFallBackToTheBodyKeys() {
        createTable("EmptyKeys");

        given()
            .contentType("application/json")
            .body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}")
            .when().put("/{account}/EmptyKeys(PartitionKey='',RowKey='')", ACCOUNT);

        given()
            .when().get("/{account}/EmptyKeys(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404);
    }

    @Test
    void aBatchMergeWhosePartitionKeyHoldsRowKeyTextKeepsBothPathKeys() {
        createTable("BatchQuoted");
        insertEntity("BatchQuoted", "{\"PartitionKey\":\"a,RowKey='x'\",\"RowKey\":\"r\",\"v\":1,\"Kept\":\"yes\"}")
            .then().statusCode(201);

        submitBatch(batchOperation("MERGE", "BatchQuoted(PartitionKey='a,RowKey=''x''',RowKey='r')",
                "{\"PartitionKey\":\"other\",\"RowKey\":\"other\",\"v\":2}"))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 204 No Content"))
            .body(not(containsString("PropertiesNeedValue")));

        given()
            .when().get("/{account}/BatchQuoted()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].PartitionKey", equalTo("a,RowKey='x'"))
            .body("value[0].v", equalTo(2))
            .body("value[0].Kept", equalTo("yes"));
    }

    @Test
    void aBatchReadsPercentEncodedPathKeysAsTheEntitysKeys() {
        createTable("BatchEncoded");
        insertEntity("BatchEncoded", "{\"PartitionKey\":\"a b\",\"RowKey\":\"100%\",\"v\":1}").then().statusCode(201);
        insertEntity("BatchEncoded", "{\"PartitionKey\":\"a b\",\"RowKey\":\"gone\"}").then().statusCode(201);

        submitBatch(
                batchOperation("MERGE", "BatchEncoded(PartitionKey='a%20b',RowKey='100%25')", "{\"v\":2}"),
                batchOperation("DELETE", "BatchEncoded(PartitionKey='a%20b',RowKey='gone')", ""))
            .then()
            .statusCode(202)
            .body(not(containsString("HTTP/1.1 404")));

        given()
            .when().get("/{account}/BatchEncoded()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].PartitionKey", equalTo("a b"))
            .body("value[0].RowKey", equalTo("100%"))
            .body("value[0].v", equalTo(2));
    }

    @Test
    void aBatchWriteWithNoKeyTupleIsMethodNotAllowedAndAppliesNothing() {
        createTable("BatchNoKeys");
        insertEntity("BatchNoKeys", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);

        for (String method : List.of("PUT", "MERGE", "PATCH", "DELETE")) {
            for (String target : List.of("BatchNoKeys", "BatchNoKeys()")) {
                submitBatch(
                        batchOperation("POST", "BatchNoKeys", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}"),
                        batchOperation(method, target, "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":2}"))
                    .then()
                    .statusCode(202)
                    .body(containsString("HTTP/1.1 405 Method Not Allowed"))
                    .body(containsString("MethodNotAllowed"))
                    .body(containsString("\"value\":\"1:The requested method is not allowed on the specified resource."));
            }
        }

        given()
            .when().get("/{account}/BatchNoKeys()", ACCOUNT)
            .then().statusCode(200)
            .body("value.size()", equalTo(1))
            .body("value[0].RowKey", equalTo("r"))
            .body("value[0].v", equalTo(1));
    }

    @Test
    void aBatchMergeWhoseTupleNamesOneKeyIsInvalidInput() {
        createTable("BatchOneKey");
        insertEntity("BatchOneKey", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);

        submitBatch(batchOperation("MERGE", "BatchOneKey(PartitionKey='p')",
                "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":2}"))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 400 Bad Request"))
            .body(containsString("InvalidInput"))
            .body(containsString("0:The number of keys specified in the URI does not match number of key "
                    + "properties for the resource 'devstoreaccount1.BatchOneKey'."));

        given()
            .when().get("/{account}/BatchOneKey(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(1));
    }

    @Test
    void aBatchDeleteOfAMissingEntityIsResourceNotFound() {
        createTable("BatchGone");

        submitBatch(batchOperation("DELETE", "BatchGone(PartitionKey='zz',RowKey='zz')", ""))
            .then()
            .statusCode(202)
            .body(containsString("HTTP/1.1 404 Not Found"))
            .body(containsString("ResourceNotFound"));
    }

    @Test
    void deletingAnAccountsTablesLeavesAnAccountWithALongerNameAlone() {
        for (String account : List.of("tabwipe", "tabwipe2")) {
            for (String table : List.of("rows", "more")) {
                given().contentType("application/json").body("{\"TableName\":\"" + table + "\"}")
                    .when().post("/" + account + "-table/Tables").then().statusCode(201);
                given().contentType("application/json").body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}")
                    .when().post("/" + account + "-table/" + table).then().statusCode(201);
            }
        }

        tables.deleteTables("tabwipe");

        given().when().get("/tabwipe-table/Tables").then().statusCode(200).body("value.size()", equalTo(0));
        for (String table : List.of("rows", "more")) {
            given().contentType("application/json").body("{\"TableName\":\"" + table + "\"}")
                .when().post("/tabwipe-table/Tables").then().statusCode(201);
            given().when().get("/tabwipe-table/" + table + "()").then().statusCode(200)
                .body("value.size()", equalTo(0));
            given().when().get("/tabwipe2-table/" + table + "(PartitionKey='p',RowKey='r')").then().statusCode(200);
        }
        given().when().get("/tabwipe2-table/Tables").then().statusCode(200).body("value.size()", equalTo(2));
    }

    @Test
    void entitiesWhoseKeysConcatenateIdenticallyStayDistinct() {
        createTable("Collide");

        given()
            .contentType("application/json")
            .body("{\"who\":\"first\"}")
            .when().put("/{account}/Collide(PartitionKey='a_b',RowKey='c')", ACCOUNT)
            .then().statusCode(204);
        given()
            .contentType("application/json")
            .body("{\"who\":\"second\"}")
            .when().put("/{account}/Collide(PartitionKey='a',RowKey='b_c')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/Collide(PartitionKey='a_b',RowKey='c')", ACCOUNT)
            .then().statusCode(200).body("who", equalTo("first"));
        given()
            .when().get("/{account}/Collide(PartitionKey='a',RowKey='b_c')", ACCOUNT)
            .then().statusCode(200).body("who", equalTo("second"));
        given()
            .when().get("/{account}/Collide()", ACCOUNT)
            .then().statusCode(200).body("value.size()", equalTo(2));

        given()
            .when().delete("/{account}/Collide(PartitionKey='a',RowKey='b_c')", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().get("/{account}/Collide(PartitionKey='a_b',RowKey='c')", ACCOUNT)
            .then().statusCode(200).body("who", equalTo("first"));
    }

    @Test
    void getTableAclOfNewTableReturnsEmptySignedIdentifiers() {
        createTable("AclEmpty");
        insertEntity("AclEmpty", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").then().statusCode(201);

        given()
            .when().get("/{account}/AclEmpty?comp=acl", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body(containsString("<SignedIdentifiers>"))
            .body(not(containsString("<SignedIdentifier>")))
            .body(not(containsString("\"value\"")));
    }

    @Test
    void setTableAclThenGetReturnsStoredPolicies() {
        createTable("AclRoundTrip");

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(2, "raud"))
            .when().put("/{account}/AclRoundTrip?comp=acl", ACCOUNT)
            .then()
            .statusCode(204);

        given()
            .when().get("/{account}/AclRoundTrip?comp=acl", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body("SignedIdentifiers.SignedIdentifier.size()", equalTo(2))
            .body("SignedIdentifiers.SignedIdentifier[0].Id", equalTo("policy-0"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Start", equalTo("2026-01-01T00:00:00.0000000Z"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Expiry", equalTo("2027-01-01T00:00:00.0000000Z"))
            .body("SignedIdentifiers.SignedIdentifier[1].AccessPolicy.Permission", equalTo("raud"));

        // The ACL lives on the table record: entities and the table listing are untouched.
        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200).body("value.TableName", hasItem("AclRoundTrip"));
        given()
            .when().get("/{account}/AclRoundTrip()", ACCOUNT)
            .then().statusCode(200).body("value.size()", equalTo(0));
    }

    @Test
    void setTableAclWithEmptyBodyClearsPolicies() {
        createTable("AclClear");
        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/AclClear?comp=acl", ACCOUNT)
            .then().statusCode(204);

        given()
            .contentType("application/xml")
            .body("")
            .when().put("/{account}/AclClear?comp=acl", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/AclClear?comp=acl", ACCOUNT)
            .then()
            .statusCode(200)
            .body(not(containsString("<SignedIdentifier>")));
    }

    @Test
    void setTableAclWithMoreThanFivePoliciesIsRejected() {
        createTable("AclTooMany");

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(6, "r"))
            .when().put("/{account}/AclTooMany?comp=acl", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument")
            .body(containsString("<Code>InvalidXmlDocument</Code>"));

        given()
            .when().get("/{account}/AclTooMany?comp=acl", ACCOUNT)
            .then().statusCode(200).body(not(containsString("<SignedIdentifier>")));
    }

    @Test
    void setTableAclWithQueuePermissionIsRejected() {
        createTable("AclBadPerm");

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "rp"))
            .when().put("/{account}/AclBadPerm?comp=acl", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");
    }

    @Test
    void tableAclOnMissingTableReturnsTableNotFound() {
        given()
            .when().get("/{account}/AclMissing?comp=acl", ACCOUNT)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "TableNotFound")
            .contentType(containsString("xml"));

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/AclMissing?comp=acl", ACCOUNT)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "TableNotFound");
    }

    private static String signedIdentifiers(int count, String permission) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers>");
        for (int i = 0; i < count; i++) {
            xml.append("<SignedIdentifier><Id>policy-").append(i).append("</Id><AccessPolicy>")
                .append("<Start>2026-01-01T00:00:00.0000000Z</Start>")
                .append("<Expiry>2027-01-01T00:00:00.0000000Z</Expiry>")
                .append("<Permission>").append(permission).append("</Permission>")
                .append("</AccessPolicy></SignedIdentifier>");
        }
        return xml.append("</SignedIdentifiers>").toString();
    }

    // Azure table names "preserve the case with which they were created, but are case-insensitive when used".

    @Test
    void anEntityWrittenThroughOneCasingIsReadThroughAnother() {
        createTable("MixedCase");

        insertEntity("mixedcase", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);
        given()
            .when().get("/{account}/MIXEDCASE(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(1));
        given()
            .when().get("/{account}/MIXEDCASE()", ACCOUNT)
            .then().statusCode(200).body("value", hasSize(1));
        given()
            .contentType("application/json").body("{\"w\":2}")
            .when().request("MERGE", "/{account}/mixedCase(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().get("/{account}/MixedCase(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(1)).body("w", equalTo(2));
        given()
            .header("If-Match", "*")
            .when().delete("/{account}/mixedCase(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().get("/{account}/MixedCase()", ACCOUNT)
            .then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void aBatchReachesATableThroughAnyCasing() {
        createTable("BatchCase");

        submitBatch(batchOperation("POST", "batchcase", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}"))
            .then().statusCode(202);
        given()
            .when().get("/{account}/BatchCase(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200);
    }

    @Test
    void createTableInAnotherCasingIsTableAlreadyExists() {
        createTable("DupCase");

        given()
            .contentType("application/json")
            .body("{\"TableName\":\"dupcase\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(409).body("'odata.error'.code", equalTo("TableAlreadyExists"));
    }

    @Test
    void listTablesKeepsTheCreatedSpellingAfterAnAclSetThroughAnotherCasing() {
        createTable("SpelledThisWay");

        given()
            .contentType("application/xml")
            .body(signedIdentifiers(1, "r"))
            .when().put("/{account}/spelledthisway?comp=acl", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().get("/{account}/SPELLEDTHISWAY?comp=acl", ACCOUNT)
            .then().statusCode(200).body(containsString("<SignedIdentifier>"));

        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200)
            .body("value.TableName", hasItem("SpelledThisWay"))
            .body("value.TableName", not(hasItem("spelledthisway")));
    }

    @Test
    void deleteTableThroughAnotherCasingRemovesItsEntities() {
        createTable("GoneCase");
        insertEntity("GoneCase", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").then().statusCode(201);

        given()
            .when().delete("/{account}/Tables('gonecase')", ACCOUNT)
            .then().statusCode(204);

        given()
            .when().get("/{account}/GoneCase(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(404).body("'odata.error'.code", equalTo("TableNotFound"));
        createTable("GoneCase");
        given()
            .when().get("/{account}/GoneCase()", ACCOUNT)
            .then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void deletingATableThatDoesNotExistIsResourceNotFound() {
        given()
            .when().delete("/{account}/Tables('NeverMade')", ACCOUNT)
            .then().statusCode(404)
            .header("x-ms-error-code", "ResourceNotFound")
            .body("'odata.error'.code", equalTo("ResourceNotFound"));

        createTable("DeletedTwice");
        given()
            .when().delete("/{account}/Tables('DeletedTwice')", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().delete("/{account}/Tables('deletedtwice')", ACCOUNT)
            .then().statusCode(404).header("x-ms-error-code", "ResourceNotFound");
    }

    @Test
    void aTableWhoseNameStartsWithTablesIsAnOrdinaryTable() {
        createTable("TablesArchive");
        insertEntity("TablesArchive", "{\"PartitionKey\":\"p\",\"RowKey\":\"r\",\"v\":1}").then().statusCode(201);

        given()
            .when().get("/{account}/TablesArchive()", ACCOUNT)
            .then().statusCode(200).body("value.RowKey", hasItem("r"));
        given()
            .when().get("/{account}/TablesArchive(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(200).body("v", equalTo(1));
        given()
            .header("If-Match", "*")
            .when().delete("/{account}/TablesArchive(PartitionKey='p',RowKey='r')", ACCOUNT)
            .then().statusCode(204);
        given()
            .when().get("/{account}/TablesArchive()", ACCOUNT)
            .then().statusCode(200).body("value", hasSize(0));
        given()
            .when().delete("/{account}/Tables('TablesArchive')", ACCOUNT)
            .then().statusCode(204);
    }

    private static void createTable(String name) {
        given()
            .contentType("application/json")
            .body("{\"TableName\":\"" + name + "\"}")
            .when().post("/{account}/Tables", ACCOUNT)
            .then().statusCode(201);
    }

    private static Response insertEntity(String table, String entityJson) {
        return given()
            .contentType("application/json")
            .body(entityJson)
            .when().post("/{account}/{table}", ACCOUNT, table);
    }

    private static Response writeEntity(String method, String path, String entityJson) {
        return given()
            .contentType("application/json")
            .body(entityJson)
            .when().request(method, "/" + ACCOUNT + "/" + path);
    }

    private static void assertInvalidInput(Response response) {
        assertBadRequest(response, "InvalidInput", "An error occurred while processing this request.");
    }

    private static void assertBadRequestInput(Response response) {
        assertBadRequest(response, "InvalidInput", "One of the request inputs is not valid.");
    }

    private static void assertPropertiesNeedValue(Response response) {
        assertBadRequest(response, "PropertiesNeedValue",
            "The values are not specified for all properties in the entity.");
    }

    private static void assertBadRequest(Response response, String code, String message) {
        response.then().statusCode(400)
            .header("x-ms-error-code", code)
            .contentType(containsString("odata=minimalmetadata"))
            .body("'odata.error'.code", equalTo(code))
            .body("'odata.error'.message.lang", equalTo("en-US"))
            .body("'odata.error'.message.value", equalTo(message));
    }

    private static void assertNoEntities(String table) {
        given()
            .when().get("/{account}/{table}()", ACCOUNT, table)
            .then().statusCode(200).body("value.size()", equalTo(0));
    }

    private static void assertNoTables() {
        given()
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200).body("value.size()", equalTo(0));
    }

    private static String batchOperation(String method, String path, String entityJson) {
        return "Content-Type: application/http\r\n"
            + "Content-Transfer-Encoding: binary\r\n\r\n"
            + method + " http://localhost/" + ACCOUNT + "/" + path + " HTTP/1.1\r\n"
            + "Content-Type: application/json\r\n\r\n"
            + entityJson + "\r\n";
    }

    @Test
    void aServiceSasWithABadSignatureIsStillServedByDefault() {
        createTable("junksas");
        String inAnHour = Instant.now().plusSeconds(3600).toString();

        // Read only, for another table and signed with nothing: strict-storage-access would refuse all three.
        given()
            .queryParam("sv", "2022-11-02").queryParam("tn", "othertable").queryParam("sp", "r")
            .queryParam("se", inAnHour).queryParam("sig", "c2lnbmF0dXJl")
            .contentType("application/json")
            .body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}")
            .when().post("/{account}/{table}", ACCOUNT, "junksas")
            .then().statusCode(201);
    }

    @Test
    void aSasOutsideItsTimeWindowIsStillServedByDefault() {
        String hourAgo = Instant.now().minusSeconds(3600).toString();
        String inAnHour = Instant.now().plusSeconds(3600).toString();

        given()
            .queryParam("sv", "2022-11-02").queryParam("sp", "r")
            .queryParam("se", hourAgo).queryParam("sig", "c2lnbmF0dXJl")
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200);
        given()
            .queryParam("sv", "2022-11-02").queryParam("sp", "r")
            .queryParam("st", inAnHour).queryParam("se", inAnHour).queryParam("sig", "c2lnbmF0dXJl")
            .when().get("/{account}/Tables", ACCOUNT)
            .then().statusCode(200);
    }

    private static Response submitBatch(String... operations) {
        String changeset = "changeset_test";
        StringBuilder body = new StringBuilder()
            .append("--batch_test\r\n")
            .append("Content-Type: multipart/mixed; boundary=").append(changeset).append("\r\n\r\n");
        for (String operation : operations) {
            body.append("--").append(changeset).append("\r\n").append(operation);
        }
        body.append("--").append(changeset).append("--\r\n")
            .append("--batch_test--\r\n");
        return given()
            .contentType("multipart/mixed; boundary=batch_test")
            .body(body.toString().getBytes(StandardCharsets.UTF_8))
            .when().post("/{account}/$batch", ACCOUNT);
    }

    // ── In-process reads (TableServiceHandler.tableExists and entities, read by other services) ──

    @Test
    void everyEntityIsReadInProcessByPartitionAndRowKeyWithItsTimestamp() {
        createInProcessTable();

        List<Map<String, Object>> entities = tables.entities("devstoreaccount1", "Hotels", null);

        assertEquals(List.of("p1/a", "p1/b", "p2/a"),
                entities.stream().map(e -> e.get("PartitionKey") + "/" + e.get("RowKey")).toList());
        assertTrue(String.valueOf(entities.getFirst().get("Timestamp"))
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
        assertEquals("Edm.Int64", entities.getFirst().get("Rating@odata.type"));
    }

    @Test
    void aFilterKeepsTheMatchingEntitiesReadInProcess() {
        createInProcessTable();

        assertEquals(List.of("p1/a", "p2/a"), tables.entities("devstoreaccount1", "Hotels", "Rating ge 4").stream()
                .map(e -> e.get("PartitionKey") + "/" + e.get("RowKey")).toList());
        assertTrue(tables.tableExists("devstoreaccount1", "Hotels"));
        assertFalse(tables.tableExists("devstoreaccount1", "Missing"));
        assertTrue(tables.entities("devstoreaccount1", "Missing", null).isEmpty());
    }

    private static void createInProcessTable() {
        given().contentType("application/json").body("{\"TableName\":\"Hotels\"}")
                .when().post("/{account}/Tables", ACCOUNT).then().statusCode(201);
        for (String entity : List.of("{\"PartitionKey\":\"p2\",\"RowKey\":\"a\",\"Rating\":4}",
                "{\"PartitionKey\":\"p1\",\"RowKey\":\"b\",\"Rating\":2}",
                "{\"PartitionKey\":\"p1\",\"RowKey\":\"a\",\"Rating\":5,\"Rating@odata.type\":\"Edm.Int64\"}")) {
            given().contentType("application/json").body(entity)
                    .when().post("/{account}/Hotels", ACCOUNT).then().statusCode(201);
        }
    }
}
