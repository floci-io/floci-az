package io.floci.az.services.cosmos;

import io.floci.az.services.cosmos.CosmosHandler.DocumentWrite;
import io.floci.az.services.cosmos.CosmosHandler.Refusal;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Document writes other services make in-process ({@link CosmosHandler#upsertDocument}), and the 2 MB item limit
 * every document write enforces.
 */
@QuarkusTest
class CosmosDocumentWriteTest {

    private static final String ACCT = "writeacct";
    private static final String BASE = "/" + ACCT + "-cosmos";
    private static final String DB = "db";
    private static final String DOCS = BASE + "/dbs/" + DB + "/colls/items/docs";

    @Inject
    CosmosHandler cosmos;

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"" + DB + "\"}")
                .post(BASE + "/dbs").then().statusCode(201);
        createContainer("items", "{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}");
    }

    // ── In-process upsert ──

    @Test
    void anUpsertCreatesThenReplacesOneItemAndTheChangeFeedRecordsBoth() {
        Map<String, Object> first = new LinkedHashMap<>(Map.of("id", "one", "pk", "p", "value", 1));
        DocumentWrite created = cosmos.upsertDocument(ACCT, DB, "items", first);
        // Latest-version mode keeps an item's last write only, so the create is read before the replace.
        changeFeed()
                .body("Documents.metadata.operationType", contains("create"))
                .body("Documents[0].metadata.lsn", is(1));
        DocumentWrite replaced = cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "one", "pk", "p", "value", 2));

        assertTrue(created.created());
        assertFalse(replaced.created());
        assertThat(replaced.document(), hasKey("_etag"));
        assertEquals(created.document().get("_rid"), replaced.document().get("_rid"), "the item keeps its _rid");
        assertThat("the caller's map is left as it was", first, not(hasKey("_rid")));

        given().header("x-ms-documentdb-partitionkey", "[\"p\"]").get(DOCS + "/one")
                .then().statusCode(200)
                .body("value", is(2))
                .body("_etag", equalTo(replaced.document().get("_etag")))
                .body("_self", equalTo("dbs/" + DB + "/colls/items/docs/one"));
        given().get(DOCS).then().statusCode(200).body("Documents.id", contains("one"));
        changeFeed()
                .body("Documents.metadata.operationType", contains("replace"))
                .body("Documents[0].current.value", is(2))
                .body("Documents[0].metadata.lsn", is(2));
    }

    @Test
    void theWrittenDocumentSharesNoNestedValueWithTheCallersMap() {
        Map<String, Object> device = new LinkedHashMap<>(Map.of("status", "on"));
        Map<String, Object> input = new LinkedHashMap<>(Map.of("id", "one", "pk", "p", "device", device));

        DocumentWrite written = cosmos.upsertDocument(ACCT, DB, "items", input);
        device.put("status", "off");

        assertEquals(Map.of("status", "on"), written.document().get("device"));
        assertThat(input, not(hasKey("_rid")));
    }

    @Test
    void aDocumentThatIsNotJsonIsRefusedAndNothingIsStored() {
        Refusal refusal = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "one", "pk", "p", "x", new Object())));

        assertEquals(400, refusal.status());
        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void anIdAzureDoesNotAllowIsRefused() {
        for (String id : List.of("a/b", "a\\b", "x".repeat(1024))) {
            Refusal refusal = assertThrows(Refusal.class,
                    () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", id, "pk", "p")), id);
            assertEquals(400, refusal.status());
        }
        cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "x".repeat(1023), "pk", "p"));
        // Learn allows every Unicode character but '/' and '\', so an id of whitespace alone is an id.
        cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "\u2003", "pk", "p"));

        given().get(DOCS).then().statusCode(200).body("_count", is(2));
    }

    @Test
    void anUpsertedItemIsTheOneAnSdkWriteAddressesAtTheSamePartition() {
        cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "one", "pk", "p", "value", 1));

        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .header("x-ms-documentdb-is-upsert", "True")
                .body("{\"id\":\"one\",\"pk\":\"p\",\"value\":2}")
                .post(DOCS).then().statusCode(200);

        given().get(DOCS).then().statusCode(200).body("Documents.value", contains(2));
    }

    @Test
    void anHttpUpsertAnswers201ForANewItemAnd200ForOneItReplacesWhichKeepsItsRid() {
        String rid = httpUpsert("{\"id\":\"one\",\"pk\":\"p\",\"value\":1}")
                .statusCode(201).extract().path("_rid");

        httpUpsert("{\"id\":\"one\",\"pk\":\"p\",\"value\":2}")
                .statusCode(200)
                .body("value", is(2))
                .body("_rid", equalTo(rid));
        given().header("x-ms-documentdb-partitionkey", "[\"p\"]").get(DOCS + "/one")
                .then().statusCode(200).body("_rid", equalTo(rid));
    }

    private static ValidatableResponse httpUpsert(String body) {
        return given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .header("x-ms-documentdb-is-upsert", "True")
                .body(body)
                .post(DOCS).then();
    }

    @Test
    void aNestedPartitionKeyPathIsReadFromTheDocument() {
        createContainer("nested", "{\"paths\":[\"/device/id\"],\"kind\":\"Hash\"}");

        cosmos.upsertDocument(ACCT, DB, "nested", Map.of("id", "m-1", "device", Map.of("id", "device-1")));

        given().header("x-ms-documentdb-partitionkey", "[\"device-1\"]")
                .get(BASE + "/dbs/" + DB + "/colls/nested/docs/m-1")
                .then().statusCode(200).body("device.id", equalTo("device-1"));
    }

    @Test
    void anItemInAHierarchicalContainerIsReadWithEveryKeyComponent() {
        createContainer("tenants", "{\"paths\":[\"/tenant\",\"/device\"],\"kind\":\"MultiHash\",\"version\":2}");

        cosmos.upsertDocument(ACCT, DB, "tenants", Map.of("id", "m-1", "tenant", "t", "device", "d"));

        given().header("x-ms-documentdb-partitionkey", "[\"t\",\"d\"]")
                .get(BASE + "/dbs/" + DB + "/colls/tenants/docs/m-1")
                .then().statusCode(200).body("device", equalTo("d"));
    }

    @Test
    void anItemWithoutItsPartitionKeyIsStoredInTheUndefinedPartition() {
        cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "loose"));

        given().header("x-ms-documentdb-partitionkey", "[{}]").get(DOCS + "/loose")
                .then().statusCode(200).body("id", equalTo("loose"));
    }

    @Test
    void anUpsertToAMissingDatabaseOrContainerIsRefusedDistinctly() {
        Refusal noDatabase = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, "nodb", "items", Map.of("id", "one")));
        Refusal noContainer = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "nocoll", Map.of("id", "one")));

        assertEquals(404, noDatabase.status());
        assertThat(noDatabase.getMessage(), containsString("Database 'nodb'"));
        assertEquals(404, noContainer.status());
        assertThat(noContainer.getMessage(), containsString("Container 'nocoll'"));
    }

    @Test
    void anUpsertWithoutADocumentOrAStringIdIsRefused() {
        Refusal noDocument = assertThrows(Refusal.class, () -> cosmos.upsertDocument(ACCT, DB, "items", null));
        Refusal noId = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("pk", "p")));
        Refusal numericId = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", 7, "pk", "p")));
        Refusal emptyId = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "", "pk", "p")));

        assertEquals(List.of(400, 400, 400, 400),
                List.of(noDocument.status(), noId.status(), numericId.status(), emptyId.status()));
        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    /** A present {@code {}} would read as the undefined-partition marker, so no object or array is a key value. */
    @Test
    void anObjectOrArrayPartitionKeyValueIsRefusedEvenWhenEmpty() {
        for (Object value : List.of(Map.of("a", 1), Map.of(), List.of("p"), List.of())) {
            Refusal refusal = assertThrows(Refusal.class,
                    () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "one", "pk", value)),
                    String.valueOf(value));
            assertEquals(400, refusal.status());
        }

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    // ── The 2 MB item limit ──

    @Test
    void anItemOverTwoMegabytesIsRefusedInProcessAndNothingIsStored() {
        Refusal refusal = assertThrows(Refusal.class,
                () -> cosmos.upsertDocument(ACCT, DB, "items", Map.of("id", "big", "pk", "p", "blob", filler())));

        assertEquals(413, refusal.status());
        assertEquals("RequestEntityTooLarge", refusal.code());
        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void anItemJustUnderTheLimitIsStored() {
        // Leaves room for the other properties and the system properties the write adds (about 200 bytes).
        String blob = "x".repeat(CosmosHandler.MAX_ITEM_BYTES - 1_000);

        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"id\":\"edge\",\"pk\":\"p\",\"blob\":\"" + blob + "\"}")
                .post(DOCS).then().statusCode(201);
    }

    @Test
    void anHttpCreateOverTheLimitIsRefusedWith413() {
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"id\":\"big\",\"pk\":\"p\",\"blob\":\"" + filler() + "\"}")
                .post(DOCS)
                .then().statusCode(413)
                .body("code", equalTo("RequestEntityTooLarge"))
                .body("message", containsString("2 MB"));

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    @Test
    void anHttpReplaceOrPatchOverTheLimitLeavesTheItemAsItWas() {
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"id\":\"one\",\"pk\":\"p\",\"value\":1}")
                .post(DOCS).then().statusCode(201);

        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"id\":\"one\",\"pk\":\"p\",\"blob\":\"" + filler() + "\"}")
                .put(DOCS + "/one").then().statusCode(413);
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"operations\":[{\"op\":\"set\",\"path\":\"/blob\",\"value\":\"" + filler() + "\"}]}")
                .patch(DOCS + "/one").then().statusCode(413);

        given().header("x-ms-documentdb-partitionkey", "[\"p\"]").get(DOCS + "/one")
                .then().statusCode(200).body("value", is(1)).body("$", not(hasKey("blob")));
    }

    /** As Azure does (the Python SDK's "batch too large" test): the request fails as a whole, not with a 207. */
    @Test
    void aBatchWithAnItemOverTheLimitIsRefusedWith413AndWritesNothing() {
        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .header("x-ms-cosmos-is-batch-request", "true")
                .body("[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"small\",\"pk\":\"p\"}},"
                        + "{\"operationType\":\"Upsert\",\"resourceBody\":{\"id\":\"big\",\"pk\":\"p\",\"blob\":\""
                        + filler() + "\"}}]")
                .post(DOCS)
                .then().statusCode(413)
                .body("code", equalTo("RequestEntityTooLarge"))
                .body("message", containsString("2 MB"));

        given().get(DOCS).then().statusCode(200).body("_count", is(0));
    }

    private static ValidatableResponse changeFeed() {
        return given().header("A-IM", "Incremental Feed")
                .header("x-ms-cosmos-changefeed-wire-format-version", "2021-09-15")
                .get(DOCS).then().statusCode(200);
    }

    private static void createContainer(String id, String partitionKey) {
        given().contentType("application/json")
                .body("{\"id\":\"" + id + "\",\"partitionKey\":" + partitionKey + "}")
                .post(BASE + "/dbs/" + DB + "/colls").then().statusCode(201);
    }

    /** A string that alone puts an item over {@link CosmosHandler#MAX_ITEM_BYTES}. */
    private static String filler() {
        return "x".repeat(CosmosHandler.MAX_ITEM_BYTES);
    }
}
