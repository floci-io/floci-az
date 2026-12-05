package io.floci.az.services.cosmos;

import io.floci.az.core.StoredObject;
import io.floci.az.core.storage.StorageBackend;
import io.floci.az.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The change feed in latest-version mode, as the SDKs request it: {@code GET .../docs} with
 * {@code A-IM: Incremental Feed}, the continuation in the response's {@code etag} and sent back as
 * {@code If-None-Match}, {@code *} to start from now, and {@code 304} with an etag when nothing is newer.
 */
@QuarkusTest
@DisplayName("Cosmos DB change feed, latest-version mode")
class CosmosChangeFeedTest {

    private static final String BASE = "/changefeedacct-cosmos";
    private static final String DB = "shop";
    private static final String COLL = BASE + "/dbs/" + DB + "/colls/orders";
    private static final String DOCS = COLL + "/docs";
    private static final String A_IM = "Incremental Feed";

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void reset() {
        given().when().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"" + DB + "\"}")
                .when().post(BASE + "/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"orders\",\"partitionKey\":{\"paths\":[\"/customer\"],\"kind\":\"Hash\"}}")
                .when().post(BASE + "/dbs/" + DB + "/colls").then().statusCode(201);
    }

    @Test
    void fromTheBeginningEveryItemComesOnceInWriteOrderWithANumericEtag() {
        create("o-2", "alice", 1);
        create("o-1", "bob", 2);
        create("o-3", "alice", 3);

        Response page = feed(null);

        assertEquals(200, page.statusCode());
        assertEquals(List.of("o-2", "o-1", "o-3"), page.jsonPath().getList("Documents.id"));
        assertEquals(3, page.jsonPath().getInt("_count"));
        assertEquals("\"3\"", page.header("etag"));
        assertEquals(List.of(1, 2, 3), page.jsonPath().getList("Documents._lsn"));
    }

    @Test
    void fromNowNothingIsReturnedButTheEtagLetsTheNextReadPickUpLaterWrites() {
        create("o-1", "alice", 1);

        Response now = given().header("A-IM", A_IM).header("If-None-Match", "*").when().get(DOCS);
        assertEquals(304, now.statusCode());
        assertEquals("\"1\"", now.header("etag"));

        create("o-2", "bob", 2);
        Response next = feed(now.header("etag"));
        assertEquals(200, next.statusCode());
        assertEquals(List.of("o-2"), next.jsonPath().getList("Documents.id"));
    }

    @Test
    void aContinuationWithNothingNewerIsNotModifiedAndStillCarriesTheEtag() {
        create("o-1", "alice", 1);
        String etag = feed(null).header("etag");

        Response again = feed(etag);

        assertEquals(304, again.statusCode());
        assertEquals(etag, again.header("etag"));
    }

    @Test
    void anUpdatedItemMovesToItsLatestWriteAndADeletedOneIsNotShown() {
        create("o-1", "alice", 1);
        create("o-2", "bob", 2);
        create("o-3", "carol", 3);
        String etag = feed(null).header("etag");

        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .body("{\"id\":\"o-1\",\"customer\":\"alice\",\"total\":10}")
                .when().put(DOCS + "/o-1").then().statusCode(200);
        given().header("x-ms-documentdb-partitionkey", "[\"bob\"]")
                .when().delete(DOCS + "/o-2").then().statusCode(204);

        Response changes = feed(etag);
        assertEquals(List.of("o-1"), changes.jsonPath().getList("Documents.id"));
        assertEquals(10, changes.jsonPath().getInt("Documents[0].total"));

        Response all = feed(null);
        assertEquals(List.of("o-3", "o-1"), all.jsonPath().getList("Documents.id"));
    }

    @Test
    void thePageSizeCutsThePageAndTheEtagResumesAfterIt() {
        for (int i = 1; i <= 5; i++) {
            create("o-" + i, "alice", i);
        }

        Response first = given().header("A-IM", A_IM).header("x-ms-max-item-count", "2").when().get(DOCS);
        assertEquals(List.of("o-1", "o-2"), first.jsonPath().getList("Documents.id"));
        assertEquals("\"2\"", first.header("etag"));

        Response second = given().header("A-IM", A_IM).header("x-ms-max-item-count", "2")
                .header("If-None-Match", first.header("etag")).when().get(DOCS);
        assertEquals(List.of("o-3", "o-4"), second.jsonPath().getList("Documents.id"));
    }

    @Test
    void aPartitionKeyLimitsTheFeedToThatLogicalPartition() {
        create("o-1", "alice", 1);
        create("o-2", "bob", 2);
        create("o-3", "alice", 3);

        given().header("A-IM", A_IM).header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .when().get(DOCS)
                .then().statusCode(200)
                .body("Documents.id", contains("o-1", "o-3"));
    }

    @Test
    void theContainerCanBeNamedByResourceIds() {
        create("o-1", "alice", 1);
        String dbRid = given().when().get(BASE + "/dbs/" + DB).then().statusCode(200).extract().path("_rid");
        String collRid = given().when().get(COLL).then().statusCode(200).extract().path("_rid");

        given().header("A-IM", A_IM).header("x-ms-documentdb-partitionkeyrangeid", collRid + ",0")
                .when().get(BASE + "/dbs/" + dbRid + "/colls/" + collRid + "/docs")
                .then().statusCode(200)
                .body("Documents.id", contains("o-1"))
                .header("etag", equalTo("\"1\""));
    }

    @Test
    void theWireFormatHeaderWrapsEachItemWithItsMetadata() {
        create("o-1", "alice", 1);
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .body("{\"id\":\"o-1\",\"customer\":\"alice\",\"total\":2}")
                .when().put(DOCS + "/o-1").then().statusCode(200);
        create("o-2", "bob", 3);

        given().header("A-IM", A_IM).header("x-ms-cosmos-changefeed-wire-format-version", "2021-09-15")
                .when().get(DOCS)
                .then().statusCode(200)
                .body("Documents[0].current.id", equalTo("o-1"))
                .body("Documents[0].metadata.lsn", equalTo(2))
                .body("Documents[0].metadata.operationType", equalTo("replace"))
                .body("Documents[0].metadata.crts", notNullValue())
                .body("Documents[1].metadata.operationType", equalTo("create"));
    }

    @Test
    void ifModifiedSinceInTheFutureReturnsNothing() {
        create("o-1", "alice", 1);
        String tomorrow = ZonedDateTime.now(ZoneOffset.UTC).plusDays(1).format(DateTimeFormatter.RFC_1123_DATE_TIME);

        given().header("A-IM", A_IM).header("If-Modified-Since", tomorrow)
                .when().get(DOCS)
                .then().statusCode(304)
                .header("etag", matchesPattern("\"\\d+\""));
    }

    @Test
    void aPlainReadFeedIsUnchanged() {
        create("o-1", "alice", 1);

        Response plain = given().when().get(DOCS);
        assertEquals(200, plain.statusCode());
        assertTrue(plain.header("etag") == null, "a read feed carries no change feed etag");
        plain.then().body("Documents[0]", not(hasKey("_lsn")));
    }

    @Test
    void aTransactionalBatchStampsEachWriteInOrder() {
        create("o-1", "alice", 1);
        String etag = feed(null).header("etag");

        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .header("x-ms-cosmos-is-batch-request", "true")
                .body("""
                        [
                          {"operationType":"Create","resourceBody":{"id":"o-2","customer":"alice","total":2}},
                          {"operationType":"Replace","id":"o-1","resourceBody":{"id":"o-1","customer":"alice","total":9}}
                        ]""")
                .when().post(DOCS).then().statusCode(200);

        given().header("A-IM", A_IM).header("If-None-Match", etag)
                .header("x-ms-cosmos-changefeed-wire-format-version", "2021-09-15")
                .when().get(DOCS)
                .then().statusCode(200)
                .header("etag", equalTo("\"3\""))
                .body("Documents.current.id", contains("o-2", "o-1"))
                .body("Documents.metadata.operationType", contains("create", "replace"));
    }

    @Test
    void anItemDeletedAndCreatedAgainInOneBatchIsReportedAsACreate() {
        create("o-1", "alice", 1);

        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .header("x-ms-cosmos-is-batch-request", "true")
                .body("""
                        [
                          {"operationType":"Delete","id":"o-1"},
                          {"operationType":"Create","resourceBody":{"id":"o-1","customer":"alice","total":5}}
                        ]""")
                .when().post(DOCS).then().statusCode(200);

        given().header("A-IM", A_IM).header("If-None-Match", "\"1\"")
                .header("x-ms-cosmos-changefeed-wire-format-version", "2021-09-15")
                .when().get(DOCS)
                .then().statusCode(200)
                .body("Documents.current.id", contains("o-1"))
                .body("Documents.metadata.operationType", contains("create"));
    }

    @Test
    void upsertingAnExpiredItemInABatchIsReportedAsACreate() {
        given().when().delete(COLL).then().statusCode(204);
        given().contentType("application/json")
                .body("{\"id\":\"orders\",\"defaultTtl\":-1,\"partitionKey\":{\"paths\":[\"/customer\"],\"kind\":\"Hash\"}}")
                .when().post(BASE + "/dbs/" + DB + "/colls").then().statusCode(201);
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .body("{\"id\":\"o-1\",\"customer\":\"alice\",\"total\":1,\"ttl\":60}")
                .when().post(DOCS).then().statusCode(201);
        // Age the stored item past its ttl without waiting for it.
        StorageBackend<String, StoredObject> store = storageFactory.create("cosmos");
        for (StoredObject item : store.scan(key -> key.contains("|doc|" + DB + "|orders|"))) {
            String json = new String(item.data(), StandardCharsets.UTF_8).replaceFirst("\"_ts\":\\d+", "\"_ts\":1");
            store.put(item.key(), new StoredObject(item.key(), json.getBytes(StandardCharsets.UTF_8), item.metadata(),
                    item.lastModified(), item.etag()));
        }

        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"alice\"]")
                .header("x-ms-cosmos-is-batch-request", "true")
                .body("""
                        [
                          {"operationType":"Upsert","resourceBody":{"id":"o-1","customer":"alice","total":5}}
                        ]""")
                .when().post(DOCS).then().statusCode(200);

        given().header("A-IM", A_IM).header("If-None-Match", "\"1\"")
                .header("x-ms-cosmos-changefeed-wire-format-version", "2021-09-15")
                .when().get(DOCS)
                .then().statusCode(200)
                .body("Documents.current.id", contains("o-1"))
                .body("Documents.metadata.operationType", contains("create"));
    }

    @Test
    void recreatingTheContainerStartsItsFeedOver() {
        create("o-1", "alice", 1);
        given().when().delete(COLL).then().statusCode(204);
        given().contentType("application/json")
                .body("{\"id\":\"orders\",\"partitionKey\":{\"paths\":[\"/customer\"],\"kind\":\"Hash\"}}")
                .when().post(BASE + "/dbs/" + DB + "/colls").then().statusCode(201);

        Response empty = feed(null);
        assertEquals(304, empty.statusCode());
        assertEquals("\"0\"", empty.header("etag"));
    }

    @Test
    void itemsStoredBeforePositionsExistedGetPositionsSoEveryPageResumesAndLaterWritesFollow() {
        for (int i = 1; i <= 3; i++) {
            create("o-" + i, "alice", i);
        }
        // What an upgraded store holds: items, and no change feed metadata at all.
        StorageBackend<String, StoredObject> store = storageFactory.create("cosmos");
        for (StoredObject item : store.scan(key -> key.contains("|doc|" + DB + "|orders|"))) {
            store.put(item.key(), new StoredObject(item.key(), item.data(), Map.of(), item.lastModified(), item.etag()));
        }
        for (StoredObject position : store.scan(key -> key.endsWith("|lsn|" + DB + "|orders"))) {
            store.delete(position.key());
        }

        Response first = given().header("A-IM", A_IM).header("x-ms-max-item-count", "2").when().get(DOCS);
        assertEquals(List.of("o-1", "o-2"), first.jsonPath().getList("Documents.id"));
        assertEquals("\"2\"", first.header("etag"));

        Response second = given().header("A-IM", A_IM).header("x-ms-max-item-count", "2")
                .header("If-None-Match", first.header("etag")).when().get(DOCS);
        assertEquals(List.of("o-3"), second.jsonPath().getList("Documents.id"));
        assertEquals("\"3\"", second.header("etag"));
        for (StoredObject item : store.scan(key -> key.contains("|doc|" + DB + "|orders|"))) {
            assertTrue(item.metadata().containsKey(CosmosChangeFeed.META_LSN), "position persisted for " + item.key());
        }

        create("o-4", "alice", 4);
        Response later = feed(second.header("etag"));
        assertEquals(List.of("o-4"), later.jsonPath().getList("Documents.id"));
        assertEquals("\"4\"", later.header("etag"));
    }

    private static void create(String id, String customer, int total) {
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"" + customer + "\"]")
                .body("{\"id\":\"" + id + "\",\"customer\":\"" + customer + "\",\"total\":" + total + "}")
                .when().post(DOCS).then().statusCode(201);
    }

    private static Response feed(String ifNoneMatch) {
        if (ifNoneMatch == null) {
            return given().header("A-IM", A_IM).when().get(DOCS);
        }
        return given().header("A-IM", A_IM).header("If-None-Match", ifNoneMatch).when().get(DOCS);
    }
}
