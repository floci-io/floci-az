package io.floci.az.services.search;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Data sources, skillsets and indexers on the search data plane, and indexer runs that read floci-az's own Blob,
 * Table and Cosmos DB services. The shapes and texts are the ones the SDK test recordings show, where they show one.
 */
@QuarkusTest
@DisplayName("Azure AI Search: indexers")
class SearchIndexersTest {

    private static final String SERVICE = "indexersvc";
    private static final String BASE = "/" + SERVICE + "-search";
    private static final String API = "?api-version=2026-04-01";
    private static final String STORAGE = "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=a2V5";
    private static final String CONTAINER = "/devstoreaccount1/docs";

    private static final String NOTES = """
            {"name": "notes", "fields": [
              {"name": "id", "type": "Edm.String", "key": true},
              {"name": "content", "type": "Edm.String"},
              {"name": "metadata_storage_name", "type": "Edm.String"},
              {"name": "metadata_storage_size", "type": "Edm.Int64"},
              {"name": "title", "type": "Edm.String"},
              {"name": "rating", "type": "Edm.Int32"}]}""";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body(NOTES).post(BASE + "/indexes" + API).then().statusCode(201);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static Response post(String collection, String body) {
        return given().contentType("application/json").body(body).post(BASE + "/" + collection + API);
    }

    private static void blob(String name, String contentType, String content) {
        given().header("x-ms-blob-type", "BlockBlob").header("x-ms-blob-content-type", contentType)
                .body(content).put(CONTAINER + "/" + name).then().statusCode(201);
    }

    private static void container() {
        given().put(CONTAINER + "?restype=container").then().statusCode(201);
    }

    private static String dataSource(String name, String type, String connection, String container) {
        return "{\"name\": \"" + name + "\", \"type\": \"" + type + "\", \"credentials\": {\"connectionString\": \""
                + connection + "\"}, \"container\": {\"name\": \"" + container + "\"}}";
    }

    /** The indexer's status once its last run has finished. */
    private static JsonPath finished(String indexer) {
        for (int i = 0; i < 200; i++) {
            JsonPath status = given().get(BASE + "/indexers('" + indexer + "')/search.status" + API).then()
                    .statusCode(200).extract().jsonPath();
            String last = status.getString("lastResult.status");
            if (last != null && !"inProgress".equals(last)) {
                return status;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("The indexer " + indexer + " did not finish a run");
    }

    private static JsonPath document(String index, String key) {
        return given().get(BASE + "/indexes('" + index + "')/docs('" + key + "')" + API).then().statusCode(200)
                .extract().jsonPath();
    }

    private static int count(String index) {
        return Integer.parseInt(given().get(BASE + "/indexes('" + index + "')/docs/$count" + API).then()
                .statusCode(200).extract().asString());
    }

    // ── Data sources ─────────────────────────────────────────────────────────

    @Test
    void aDataSourceIsAnsweredAsRecordedWithItsConnectionStringHidden() {
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201)
                .header("Location", endsWith(BASE + "/datasources('blobs')" + API))
                .body("keySet()", contains("@odata.context", "@odata.etag", "name", "description", "type",
                        "subtype", "credentials", "container", "dataChangeDetectionPolicy",
                        "dataDeletionDetectionPolicy", "encryptionKey", "identity"))
                .body("'@odata.context'", endsWith(BASE + "/$metadata#datasources/$entity"))
                .body("credentials.connectionString", nullValue())
                .body("container.query", nullValue());

        post("datasources", dataSource("bad", "thistypedoesnotexist", STORAGE, "docs")).then().statusCode(400)
                .body("error.code", equalTo(""))
                .body("error.message", equalTo("Data source type 'thistypedoesnotexist' is not supported"));
        given().get(BASE + "/datasources('missing')" + API).then().statusCode(404)
                .body("error.message", equalTo("No data source with the name 'missing' was found in service '"
                        + SERVICE + "'."));
        given().delete(BASE + "/datasources('missing')" + API).then().statusCode(404)
                .body("error.message", equalTo("No datasource with the name 'missing' was found in a service named '"
                        + SERVICE + "'."));
        given().get(BASE + "/datasources" + API).then().statusCode(200).body("value.name", contains("blobs"));
    }

    @Test
    void anUnchangedConnectionStringKeepsTheStoredOneAndAnIndexerStillReadsIt() {
        container();
        blob("a.txt", "text/plain", "alpha");
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        given().contentType("application/json").body(dataSource("blobs", "azureblob", "<unchanged>", "docs"))
                .put(BASE + "/datasources('blobs')" + API).then().statusCode(200);
        post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\"}")
                .then().statusCode(201);

        assertThat(finished("ix").getString("lastResult.status"), equalTo("success"));
    }

    // ── Indexers ─────────────────────────────────────────────────────────────

    @Test
    void anIndexerIsAnsweredAsRecordedAndRefusesAMissingDataSource() {
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        post("indexers", "{\"name\": \"bad\", \"dataSourceName\": \"thisdatasourcedoesnotexist\","
                + " \"targetIndexName\": \"notes\"}").then().statusCode(400)
                .body("error.code", equalTo(""))
                .body("error.message", equalTo("This indexer refers to a data source 'thisdatasourcedoesnotexist'"
                        + " that doesn't exist"));

        post("indexers", """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes", "disabled": true,
                 "schedule": {"interval": "P1D"}, "parameters": {"batchSize": 20},
                 "fieldMappings": [{"sourceFieldName": "title"}]}""").then().statusCode(201)
                .body("keySet()", contains("@odata.context", "@odata.etag", "name", "description",
                        "dataSourceName", "skillsetName", "targetIndexName", "disabled", "schedule", "parameters",
                        "fieldMappings", "outputFieldMappings", "encryptionKey"))
                .body("schedule.interval", equalTo("P1D"))
                .body("schedule.startTime", not(nullValue()))
                .body("parameters.batchSize", equalTo(20))
                .body("parameters.maxFailedItems", nullValue())
                .body("parameters.configuration", equalTo(Map.of()))
                .body("fieldMappings[0].targetFieldName", equalTo("title"))
                .body("fieldMappings[0].mappingFunction", nullValue())
                .body("outputFieldMappings", hasSize(0));

        given().get(BASE + "/indexers('nope')/search.status" + API).then().statusCode(404)
                .body("error.message", equalTo("Indexer 'nope' was not found in service '" + SERVICE + "'."));
        // A disabled indexer does not run on create, and has no history.
        given().get(BASE + "/indexers('ix')/search.status" + API).then().statusCode(200)
                .body("status", equalTo("running"))
                .body("lastResult", nullValue())
                .body("executionHistory", hasSize(0))
                .body("limits.maxRunTime", equalTo("P1D"));

        // Whole Int32 values, -1 the least limit, and a startTime in Edm.DateTimeOffset's range.
        for (String parameters : List.of("{\"maxFailedItems\": -2}", "{\"batchSize\": 1.5}",
                "{\"maxFailedItemsPerBatch\": 3000000000}", "{\"batchSize\": 0}")) {
            post("indexers", "{\"name\": \"odd\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\","
                    + " \"parameters\": " + parameters + "}").then().statusCode(400);
        }
        post("indexers", "{\"name\": \"odd\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\","
                + " \"schedule\": {\"interval\": \"PT1H\", \"startTime\": \"+10000-01-01T00:00:00Z\"}}")
                .then().statusCode(400);
        given().get(BASE + "/indexers('odd')" + API).then().statusCode(404);

        // The previews' operations: absent from the stable api-versions.
        given().post(BASE + "/indexers('ix')/search.resetdocs" + API).then().statusCode(404);
        given().post(BASE + "/indexers('ix')/search.resync" + API).then().statusCode(404);
        given().contentType("application/json").body("{}")
                .post(BASE + "/indexers('ix')/search.resetdocs?api-version=2025-11-01-preview").then().statusCode(204);
        given().post(BASE + "/indexers('ix')/search.resync?api-version=2026-10-01").then().statusCode(204);
    }

    @Test
    void aBlobIndexerRunsOnCreateWithMetadataContentAndAWarningForBinaryBlobs() {
        container();
        blob("notes/one.txt", "text/plain", "the first note");
        blob("notes/two.html", "text/html", "<html><body><p>second &amp; last</p></body></html>");
        blob("notes/pic.png", "image/png", "not really a png");
        blob("elsewhere.txt", "text/plain", "outside the folder");
        post("datasources", """
                {"name": "blobs", "type": "azureblob", "credentials": {"connectionString": "%s"},
                 "container": {"name": "docs", "query": "/notes/"}}""".formatted(STORAGE)).then().statusCode(201);
        post("indexers", """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes",
                 "fieldMappings": [{"sourceFieldName": "metadata_storage_path", "targetFieldName": "id",
                                    "mappingFunction": {"name": "base64Encode"}},
                                   {"sourceFieldName": "metadata_storage_size", "targetFieldName": "title"}]}""")
                .then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("success"));
        assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(3));
        assertThat(status.getInt("lastResult.itemsFailed"), equalTo(0));
        assertThat(status.getList("lastResult.warnings.key"), contains(endsWith("/docs/notes/pic.png")));
        assertThat(status.getString("lastResult.initialTrackingState"), containsString("nameHighWaterMark"));
        assertThat(count("notes"), equalTo(3));
        String key = SearchIndexerMappings.base64Encode("https://devstoreaccount1.blob.core.windows.net/docs/notes/"
                + "two.html", true);
        JsonPath html = document("notes", key);
        assertThat(html.getString("content"), equalTo("second & last"));
        assertThat(html.getString("metadata_storage_name"), equalTo("two.html"));
        // A number fills a string field as its text.
        assertThat(document("notes", SearchIndexerMappings.base64Encode("https://devstoreaccount1.blob.core.windows"
                + ".net/docs/notes/one.txt", true)).getString("title"), equalTo("14"));

        // Nothing changed: the next run reads nothing. After a reset, it reads everything again.
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        assertThat(finished("ix").getInt("lastResult.itemsProcessed"), equalTo(0));
        given().post(BASE + "/indexers('ix')/search.reset" + API).then().statusCode(204);
        given().get(BASE + "/indexers('ix')/search.status" + API).then()
                .body("lastResult.status", equalTo("reset"));
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        JsonPath again = finished("ix");
        assertThat(again.getInt("lastResult.itemsProcessed"), equalTo(3));
        assertThat(again.getList("executionHistory.status"), contains("success", "reset", "success", "success"));
    }

    @Test
    void aBadDocumentFailsAloneUntilMaxFailedItemsStopsTheRun() {
        container();
        blob("rows.csv", "text/csv", "id,title,rating\nr1,first,5\nr2,second,notanumber\nr3,third,4\n");
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        post("indexers", """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes",
                 "parameters": {"maxFailedItems": -1, "maxFailedItemsPerBatch": -1,
                                "configuration": {"parsingMode": "delimitedText", "firstLineContainsHeaders": true}}}
                """).then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("success"));
        assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(3));
        assertThat(status.getInt("lastResult.itemsFailed"), equalTo(1));
        assertThat(status.getString("lastResult.errors[0].key"), equalTo("r2"));
        assertThat(document("notes", "r3").getString("title"), equalTo("third"));

        // With the default of no failed items allowed, the same run fails.
        given().contentType("application/json").body("""
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes",
                 "parameters": {"configuration": {"parsingMode": "delimitedText"}}}""")
                .put(BASE + "/indexers('ix')" + API).then().statusCode(200);
        given().post(BASE + "/indexers('ix')/search.reset" + API).then().statusCode(204);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        JsonPath failed = finished("ix");
        assertThat(failed.getString("lastResult.status"), equalTo("transientFailure"));
        assertThat(failed.getString("lastResult.errorMessage"), containsString("maxFailedItems"));
    }

    @Test
    void aQuotedCsvValueKeepsItsLineBreaksAndASoftDeletedCsvBlobTakesItsRows() {
        container();
        blob("rows.csv", "text/csv", "title,rating\r\n\"two\nlines, and a \"\"quote\"\"\",5\r\nsecond,4\r\n");
        post("datasources", """
                {"name": "blobs", "type": "azureblob", "credentials": {"connectionString": "%s"},
                 "container": {"name": "docs"},
                 "dataDeletionDetectionPolicy": {"@odata.type": "%s", "softDeleteColumnName": "gone",
                                                 "softDeleteMarkerValue": "yes"}}"""
                .formatted(STORAGE, SearchDataSources.SOFT_DELETE_POLICY)).then().statusCode(201);
        post("indexers", """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes",
                 "parameters": {"configuration": {"parsingMode": "delimitedText", "firstLineContainsHeaders": true}}}
                """).then().statusCode(201);
        JsonPath status = finished("ix");
        assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(2));
        assertThat(count("notes"), equalTo(2));
        String rows = SearchIndexerMappings.base64Encode("https://devstoreaccount1.blob.core.windows.net/docs/rows.csv",
                true);
        assertThat(document("notes", rows + "_1").getString("title"), equalTo("two\nlines, and a \"quote\""));
        assertThat(document("notes", rows + "_2").getString("title"), equalTo("second"));

        // Marked deleted, the blob takes every row it gave out of the index.
        given().header("x-ms-meta-gone", "yes").put(CONTAINER + "/rows.csv?comp=metadata").then().statusCode(200);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        JsonPath deleted = finished("ix");
        assertThat(deleted.getString("lastResult.status"), equalTo("success"));
        assertThat(deleted.getInt("lastResult.itemsFailed"), equalTo(0));
        assertThat(count("notes"), equalTo(0));

        // A quote left open is a parsing error, not rows cut short.
        blob("open.csv", "text/csv", "title,rating\n\"never closed,1\n");
        given().post(BASE + "/indexers('ix')/search.reset" + API).then().statusCode(204);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        assertThat(finished("ix").getString("lastResult.errors[0].errorMessage"), containsString("quoted value"));
    }

    @Test
    void blobMetadataSkipsBlobsAndAnUnparsableBlobFailsInItsBatch() {
        container();
        blob("a.json", "application/json", "{\"id\": \"a\", \"title\": \"A\"}");
        blob("b.json", "application/json", "{not json");
        for (String skip : List.of("Skip", "SkipContent")) {
            given().header("x-ms-blob-type", "BlockBlob").header("x-ms-meta-AzureSearch_" + skip, "true")
                    .body("{\"id\": \"" + skip + "\"}").put(CONTAINER + "/" + skip + ".json").then().statusCode(201);
        }
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        String indexer = """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes",
                 "parameters": {"maxFailedItems": -1, "maxFailedItemsPerBatch": %d,
                                "configuration": {"parsingMode": "json", "failOnUnprocessableDocument": %b}}}""";
        // The unparsable blob counts in its batch like any failed item.
        post("indexers", indexer.formatted(0, false)).then().statusCode(201);
        JsonPath strict = finished("ix");
        assertThat(strict.getString("lastResult.status"), equalTo("transientFailure"));
        assertThat(strict.getString("lastResult.errorMessage"), containsString("maxFailedItemsPerBatch"));

        given().contentType("application/json").body(indexer.formatted(-1, false))
                .put(BASE + "/indexers('ix')" + API).then().statusCode(200);
        JsonPath lenient = finished("ix");
        // AzureSearch_Skip leaves its blob out; AzureSearch_SkipContent indexes its metadata only.
        assertThat(lenient.getString("lastResult.status"), equalTo("success"));
        assertThat(lenient.getInt("lastResult.itemsProcessed"), equalTo(3));
        assertThat(lenient.getInt("lastResult.itemsFailed"), equalTo(1));
        assertThat(lenient.getString("lastResult.errors[0].name"), equalTo("DocumentParsing"));
        assertThat(count("notes"), equalTo(2));
        assertThat(document("notes", "a").getString("title"), equalTo("A"));

        given().contentType("application/json").body(indexer.formatted(-1, true))
                .put(BASE + "/indexers('ix')" + API).then().statusCode(200);
        finished("ix");
        given().post(BASE + "/indexers('ix')/search.reset" + API).then().statusCode(204);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        JsonPath failing = finished("ix");
        assertThat(failing.getString("lastResult.status"), equalTo("transientFailure"));
        assertThat(failing.getString("lastResult.errorMessage"), containsString("failOnUnprocessableDocument"));
    }

    @Test
    void aMissingContainerIsATransientFailure() {
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "nowhere")).then().statusCode(201);
        post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\"}")
                .then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("transientFailure"));
        assertThat(status.getString("lastResult.errorMessage"),
                equalTo("The container 'nowhere' does not exist in storage account 'devstoreaccount1'."));
    }

    @Test
    void aTableIndexerKeysEntitiesByPartitionAndRowKey() {
        given().contentType("application/json").body("{\"TableName\": \"Notes\"}")
                .post("/devstoreaccount1-table/Tables").then().statusCode(201);
        for (String row : List.of("a", "b")) {
            given().contentType("application/json")
                    .body("{\"PartitionKey\": \"p\", \"RowKey\": \"" + row + "\", \"title\": \"row " + row
                            + "\", \"rating\": 3}")
                    .post("/devstoreaccount1-table/Notes").then().statusCode(201);
        }
        post("datasources", dataSource("rows", "azuretable", STORAGE, "Notes")).then().statusCode(201);
        post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"rows\", \"targetIndexName\": \"notes\"}")
                .then().statusCode(201);

        assertThat(finished("ix").getInt("lastResult.itemsProcessed"), equalTo(2));
        assertThat(document("notes", SearchIndexerMappings.base64Encode("pb", true)).getString("title"),
                equalTo("row b"));
    }

    @Test
    void aSoftDeletedItemIsRemovedAndOneWithoutAKeyFailsAlone() {
        given().contentType("application/json").body("{\"TableName\": \"Gone\"}")
                .post("/devstoreaccount1-table/Tables").then().statusCode(201);
        for (String entity : List.of("{\"RowKey\": \"a\", \"docId\": \"A\", \"title\": \"kept\"}",
                "{\"RowKey\": \"b\", \"docId\": \"B\", \"isDeleted\": \"true\"}",
                "{\"RowKey\": \"c\", \"isDeleted\": \"true\"}")) {
            given().contentType("application/json").body("{\"PartitionKey\": \"p\", " + entity.substring(1))
                    .post("/devstoreaccount1-table/Gone").then().statusCode(201);
        }
        // B was indexed before; its soft delete removes it.
        given().contentType("application/json")
                .body("{\"value\": [{\"@search.action\": \"upload\", \"id\": \"B\", \"title\": \"to go\"}]}")
                .post(BASE + "/indexes('notes')/docs/search.index" + API).then().statusCode(200);
        post("datasources", """
                {"name": "rows", "type": "azuretable", "credentials": {"connectionString": "%s"},
                 "container": {"name": "Gone"},
                 "dataDeletionDetectionPolicy": {"@odata.type": "%s", "softDeleteColumnName": "isDeleted",
                                                 "softDeleteMarkerValue": "true"}}"""
                .formatted(STORAGE, SearchDataSources.SOFT_DELETE_POLICY)).then().statusCode(201);
        post("indexers", """
                {"name": "ix", "dataSourceName": "rows", "targetIndexName": "notes",
                 "parameters": {"maxFailedItems": -1, "maxFailedItemsPerBatch": -1},
                 "fieldMappings": [{"sourceFieldName": "docId", "targetFieldName": "id"}]}""")
                .then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("success"));
        assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(3));
        assertThat(status.getInt("lastResult.itemsFailed"), equalTo(1));
        assertThat(status.getString("lastResult.errors[0].errorMessage"), containsString("key field 'id'"));
        assertThat(count("notes"), equalTo(1));
    }

    @Test
    void anIndexerDeletedAndCreatedAgainGetsARunOfItsOwn() {
        container();
        blob("one.txt", "text/plain", "a note");
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        String indexer = "{\"name\": \"ix\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\"}";
        post("indexers", indexer).then().statusCode(201);
        given().delete(BASE + "/indexers('ix')" + API).then().statusCode(204);
        post("indexers", indexer).then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("success"));
        assertThat(status.getList("executionHistory"), hasSize(1));
        assertThat(count("notes"), equalTo(1));
    }

    @Test
    void aCosmosIndexerReadsTheContainerAndNewerDocumentsByTimestamp() {
        given().contentType("application/json").body(Map.of("id", "library"))
                .post("/booksacct-cosmos/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\": \"books\", \"partitionKey\": {\"paths\": [\"/id\"], \"kind\": \"Hash\"}}")
                .post("/booksacct-cosmos/dbs/library/colls").then().statusCode(201);
        for (String id : List.of("b1", "b2")) {
            given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"" + id + "\"]")
                    .body(Map.of("id", id, "title", "book " + id))
                    .post("/booksacct-cosmos/dbs/library/colls/books/docs").then().statusCode(201);
        }
        post("datasources", """
                {"name": "books", "type": "cosmosdb", "credentials": {"connectionString": "%s"},
                 "container": {"name": "books"},
                 "dataChangeDetectionPolicy": {"@odata.type": "%s", "highWaterMarkColumnName": "_ts"}}"""
                .formatted("AccountEndpoint=http://localhost:4577/booksacct-cosmos/;AccountKey=a2V5;Database=library",
                        SearchDataSources.HIGH_WATER_MARK_POLICY)).then().statusCode(201);
        post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"books\", \"targetIndexName\": \"notes\"}")
                .then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(2));
        assertThat(status.getString("lastResult.finalTrackingState"), containsString("\"HighWaterMark\":\""));
        assertThat(document("notes", "b1").getString("title"), equalTo("book b1"));
        // A document written after the run, even in the same second, is read by the next.
        given().contentType("application/json").header("x-ms-documentdb-partitionkey", "[\"b3\"]")
                .body(Map.of("id", "b3", "title", "book b3"))
                .post("/booksacct-cosmos/dbs/library/colls/books/docs").then().statusCode(201);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        assertThat(finished("ix").getInt("lastResult.itemsProcessed"), greaterThanOrEqualTo(1));
        assertThat(document("notes", "b3").getString("title"), equalTo("book b3"));

        // A query of the data source's own that leaves _ts out cannot be tracked, so its rows are always read.
        given().contentType("application/json").body("""
                {"name": "books", "type": "cosmosdb", "credentials": {"connectionString": "<unchanged>"},
                 "container": {"name": "books", "query": "SELECT c.id, c.title FROM c"},
                 "dataChangeDetectionPolicy": {"@odata.type": "%s", "highWaterMarkColumnName": "_ts"}}"""
                .formatted(SearchDataSources.HIGH_WATER_MARK_POLICY)).put(BASE + "/datasources('books')" + API)
                .then().statusCode(200);
        given().post(BASE + "/indexers('ix')/search.run" + API).then().statusCode(202);
        assertThat(finished("ix").getInt("lastResult.itemsProcessed"), equalTo(3));
    }

    // ── Skillsets ────────────────────────────────────────────────────────────

    @Test
    void aSkillsetIsAnsweredWithEachPropertyOfItsSkillsAndRefusesASkillTheVersionLacks() {
        post("skillsets", """
                {"name": "split", "skills": [{"@odata.type": "#Microsoft.Skills.Text.SplitSkill",
                  "inputs": [{"name": "text", "source": "/document/content"}],
                  "outputs": [{"name": "textItems", "targetName": "pages"}], "textSplitMode": "pages"}]}""")
                .then().statusCode(201)
                .body("keySet()", contains("@odata.context", "@odata.etag", "name", "description", "skills",
                        "cognitiveServices", "knowledgeStore", "indexProjections", "encryptionKey"))
                .body("skills[0].keySet()", contains("@odata.type", "name", "description", "context",
                        "defaultLanguageCode", "textSplitMode", "maximumPageLength", "pageOverlapLength",
                        "maximumPagesToTake", "inputs", "outputs"))
                .body("skills[0].name", equalTo("#1"))
                .body("skills[0].context", equalTo("/document"))
                .body("skills[0].inputs[0].inputs", hasSize(0));

        given().contentType("application/json").body("""
                {"name": "cu", "skills": [{"@odata.type": "#Microsoft.Skills.Util.ContentUnderstandingSkill",
                  "inputs": [], "outputs": []}]}""").post(BASE + "/skillsets?api-version=2025-09-01")
                .then().statusCode(400)
                .body("error.message", equalTo("The request is invalid. Details: The requested API version does not"
                        + " support the resource Microsoft.Skills.Util.ContentUnderstandingSkill. Make sure to use"
                        + " API version beginning with 2025-11-01-Preview"));
        given().get(BASE + "/skillsets('missing')" + API).then().statusCode(404)
                .body("error.message", equalTo("No skillset with the name 'missing' was found in service '"
                        + SERVICE + "'."));

        // Learn's split limits: pages of 300 to 50000 characters, an overlap under half a page.
        for (String split : List.of("\"maximumPageLength\": 25",
                "\"maximumPageLength\": 1000, \"pageOverlapLength\": 500", "\"maximumPagesToTake\": -1")) {
            post("skillsets", """
                    {"name": "splits", "skills": [{"@odata.type": "#Microsoft.Skills.Text.SplitSkill", %s,
                      "inputs": [{"name": "text", "source": "/document/content"}],
                      "outputs": [{"name": "textItems"}]}]}""".formatted(split)).then().statusCode(400);
        }
        // An embedding no longer than its model's, and projection mappings that name a field and a source.
        for (String dimensions : List.of("0", "3073", "1.5")) {
            post("skillsets", """
                    {"name": "embeds", "skills": [{"@odata.type": "#Microsoft.Skills.Text.AzureOpenAIEmbeddingSkill",
                      "modelName": "text-embedding-3-large", "dimensions": %s,
                      "inputs": [{"name": "text", "source": "/document/content"}],
                      "outputs": [{"name": "embedding"}]}]}""".formatted(dimensions)).then().statusCode(400);
        }
        post("skillsets", """
                {"name": "embeds", "skills": [{"@odata.type": "#Microsoft.Skills.Text.AzureOpenAIEmbeddingSkill",
                  "modelName": "text-embedding-ada-002", "dimensions": 1537,
                  "inputs": [{"name": "text", "source": "/document/content"}], "outputs": [{"name": "embedding"}]}]}""")
                .then().statusCode(400).body("error.message", containsString("between 1 and 1536"));
        for (String mapping : List.of("\"chunk\"", "{\"source\": \"/document/pages/*\"}", "{\"name\": \"chunk\"}",
                "{\"name\": \"shape\", \"inputs\": [{\"name\": \"inner\"}]}")) {
            post("skillsets", """
                    {"name": "projects", "skills": [],
                     "indexProjections": {"selectors": [{"targetIndexName": "notes", "parentKeyFieldName": "title",
                       "sourceContext": "/document/pages/*", "mappings": [%s]}]}}""".formatted(mapping))
                    .then().statusCode(400).body("error.message", containsString("index projection selector"));
        }
        given().post(BASE + "/skillsets('split')/search.resetskills" + API).then().statusCode(404);
        given().contentType("application/json").body("{}")
                .post(BASE + "/skillsets('split')/search.resetskills?api-version=2025-11-01-preview").then()
                .statusCode(204);
    }

    @Test
    void anIndexerChunksAndEmbedsBlobsIntoProjectedDocuments() {
        given().contentType("application/json").body("""
                {"name": "chunks", "fields": [
                  {"name": "chunk_id", "type": "Edm.String", "key": true, "analyzer": "keyword"},
                  {"name": "parent_id", "type": "Edm.String", "filterable": true},
                  {"name": "chunk", "type": "Edm.String"},
                  {"name": "language", "type": "Edm.String"},
                  {"name": "vector", "type": "Collection(Edm.Single)", "searchable": true, "retrievable": true,
                   "dimensions": 8, "vectorSearchProfile": "p"}],
                 "vectorSearch": {"profiles": [{"name": "p", "algorithm": "a"}],
                                  "algorithms": [{"name": "a", "kind": "hnsw"}]}}""")
                .post(BASE + "/indexes" + API).then().statusCode(201);
        container();
        // Three sentences of about 200 characters, so no two fit in a page of 300, Learn's least.
        String first = "First sentence here " + "alpha ".repeat(30).strip() + ".";
        String second = "Second sentence follows " + "beta ".repeat(36).strip() + ".";
        String third = "Third one ends it " + "gamma ".repeat(30).strip() + ".";
        blob("long.txt", "text/plain", first + " " + second + " " + third);
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        post("skillsets", """
                {"name": "chunker", "skills": [
                  {"@odata.type": "#Microsoft.Skills.Text.AzureOpenAIEmbeddingSkill", "context": "/document/pages/*",
                   "dimensions": 8, "inputs": [{"name": "text", "source": "/document/pages/*"}],
                   "outputs": [{"name": "embedding", "targetName": "vector"}]},
                  {"@odata.type": "#Microsoft.Skills.Text.SplitSkill", "textSplitMode": "pages",
                   "maximumPageLength": 300, "inputs": [{"name": "text", "source": "/document/content"}],
                   "outputs": [{"name": "textItems", "targetName": "pages"}]},
                  {"@odata.type": "#Microsoft.Skills.Util.ConditionalSkill",
                   "inputs": [{"name": "condition", "source": "= $(/document/language) == null"},
                              {"name": "whenTrue", "source": "= 'en'"},
                              {"name": "whenFalse", "source": "/document/language"}],
                   "outputs": [{"name": "output", "targetName": "lang"}]},
                  {"@odata.type": "#Microsoft.Skills.Text.KeyPhraseExtractionSkill",
                   "inputs": [{"name": "text", "source": "/document/content"}],
                   "outputs": [{"name": "keyPhrases"}]}],
                 "indexProjections": {"selectors": [{"targetIndexName": "chunks", "parentKeyFieldName": "parent_id",
                   "sourceContext": "/document/pages/*",
                   "mappings": [{"name": "chunk", "source": "/document/pages/*"},
                                {"name": "vector", "source": "/document/pages/*/vector"},
                                {"name": "language", "source": "/document/lang"}]}],
                   "parameters": {"projectionMode": "skipIndexingParentDocuments"}}}""").then().statusCode(201);
        post("indexers", """
                {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "chunks", "skillsetName": "chunker",
                 "fieldMappings": [{"sourceFieldName": "metadata_storage_path", "targetFieldName": "chunk_id",
                                    "mappingFunction": {"name": "base64Encode"}}]}""").then().statusCode(201);

        JsonPath status = finished("ix");
        assertThat(status.getString("lastResult.status"), equalTo("success"));
        assertThat(status.getList("lastResult.warnings.name"), contains("Enrichment.#4"));
        String parent = SearchIndexerMappings.base64Encode("https://devstoreaccount1.blob.core.windows.net/docs/"
                + "long.txt", true);
        assertThat(count("chunks"), equalTo(3));
        JsonPath chunk = document("chunks", parent + "_pages_0");
        assertThat(chunk.getString("chunk"), equalTo(first));
        assertThat(chunk.getString("parent_id"), equalTo(parent));
        assertThat(chunk.getString("language"), equalTo("en"));
        assertThat(chunk.getList("vector"), hasSize(8));
        assertThat(List.of(document("chunks", parent + "_pages_1").getString("chunk"),
                document("chunks", parent + "_pages_2").getString("chunk")), containsInAnyOrder(second, third));
    }

    @Test
    void anItemWhoseProjectionsFailCountsOnceAndOneWithNoKeyProjectsNothing() {
        // The chunk field is a number, so every projected page fails to convert.
        given().contentType("application/json").body("""
                {"name": "pages", "fields": [
                  {"name": "page_id", "type": "Edm.String", "key": true},
                  {"name": "parent_id", "type": "Edm.String"},
                  {"name": "page", "type": "Edm.Int32"}]}""").post(BASE + "/indexes" + API).then().statusCode(201);
        container();
        blob("long.txt", "text/plain", ("alpha ".repeat(40).strip() + ". ").repeat(3).strip());
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        post("skillsets", """
                {"name": "pager", "skills": [{"@odata.type": "#Microsoft.Skills.Text.SplitSkill",
                   "maximumPageLength": 300, "inputs": [{"name": "text", "source": "/document/content"}],
                   "outputs": [{"name": "textItems", "targetName": "pages"}]}],
                 "indexProjections": {"selectors": [{"targetIndexName": "pages", "parentKeyFieldName": "parent_id",
                   "sourceContext": "/document/pages/*", "mappings": [{"name": "page", "source": "/document/pages/*"}]}],
                   "parameters": {"projectionMode": "skipIndexingParentDocuments"}}}""").then().statusCode(201);
        String indexer = """
                {"name": "%s", "dataSourceName": "blobs", "targetIndexName": "pages", "skillsetName": "pager",
                 "parameters": {"maxFailedItems": -1, "maxFailedItemsPerBatch": -1},
                 "fieldMappings": [{"sourceFieldName": "%s", "targetFieldName": "page_id",
                                    "mappingFunction": {"name": "base64Encode"}}]}""";
        post("indexers", indexer.formatted("ix", "metadata_storage_path")).then().statusCode(201);
        JsonPath pages = finished("ix");
        assertThat(pages.getInt("lastResult.itemsProcessed"), equalTo(1));
        assertThat(pages.getInt("lastResult.itemsFailed"), equalTo(1));

        // A parent with no key would give its pages no key of their own: it fails before they are made.
        post("indexers", indexer.formatted("nokey", "nosuchfield")).then().statusCode(201);
        JsonPath keyless = finished("nokey");
        assertThat(keyless.getInt("lastResult.itemsFailed"), equalTo(1));
        assertThat(keyless.getString("lastResult.errors[0].errorMessage"), containsString("parent's key"));
        assertThat(count("pages"), equalTo(0));
    }

    @Test
    void aWebApiSkillEnrichesEachMarkdownSection() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/enrich", exchange -> {
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            List<Map<String, Object>> values = JsonPath.from(sent).getList("values");
            StringBuilder answer = new StringBuilder("{\"values\": [");
            for (int i = 0; i < values.size(); i++) {
                Map<?, ?> data = (Map<?, ?>) values.get(i).get("data");
                answer.append(i == 0 ? "" : ",").append("{\"recordId\": \"").append(values.get(i).get("recordId"))
                        .append("\", \"data\": {\"shout\": \"")
                        .append(String.valueOf(data.get("text")).toUpperCase()).append("\"}}");
            }
            byte[] body = answer.append("]}").toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/broken", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"values\": [{\"recordId\": \"0\", \"data\": [1]}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            container();
            blob("guide.md", "text/markdown", "# Intro\nhello there\n## Setup\ninstall it\n");
            post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
            post("skillsets", """
                    {"name": "shouter", "skills": [{"@odata.type": "#Microsoft.Skills.Custom.WebApiSkill",
                      "uri": "http://127.0.0.1:%d/enrich",
                      "inputs": [{"name": "text", "source": "/document/content"}],
                      "outputs": [{"name": "shout"}]}]}""".formatted(server.getAddress().getPort()))
                    .then().statusCode(201);
            post("indexers", """
                    {"name": "ix", "dataSourceName": "blobs", "targetIndexName": "notes", "skillsetName": "shouter",
                     "parameters": {"configuration": {"parsingMode": "markdown"}},
                     "fieldMappings": [{"sourceFieldName": "AzureSearch_DocumentKey", "targetFieldName": "id"}],
                     "outputFieldMappings": [{"sourceFieldName": "/document/shout", "targetFieldName": "title"}]}""")
                    .then().statusCode(201);

            JsonPath status = finished("ix");
            assertThat(status.getString("lastResult.status"), equalTo("success"));
            assertThat(status.getInt("lastResult.itemsProcessed"), equalTo(2));
            String parent = SearchIndexerMappings.base64Encode("https://devstoreaccount1.blob.core.windows.net/docs/"
                    + "guide.md", true);
            JsonPath setup = document("notes", parent + "_2");
            assertThat(setup.getString("content"), equalTo("install it"));
            assertThat(setup.getString("title"), equalTo("INSTALL IT"));

            // A response whose record has a 'data' that is no object fails that document only.
            post("skillsets", """
                    {"name": "broken", "skills": [{"@odata.type": "#Microsoft.Skills.Custom.WebApiSkill",
                      "uri": "http://127.0.0.1:%d/broken", "batchSize": 1,
                      "inputs": [{"name": "text", "source": "/document/content"}],
                      "outputs": [{"name": "shout"}]}]}""".formatted(server.getAddress().getPort()))
                    .then().statusCode(201);
            post("indexers", """
                    {"name": "ix2", "dataSourceName": "blobs", "targetIndexName": "notes", "skillsetName": "broken",
                     "parameters": {"maxFailedItems": -1, "maxFailedItemsPerBatch": -1,
                                    "configuration": {"parsingMode": "markdown"}},
                     "fieldMappings": [{"sourceFieldName": "AzureSearch_DocumentKey", "targetFieldName": "id"}]}""")
                    .then().statusCode(201);
            JsonPath broken = finished("ix2");
            assertThat(broken.getString("lastResult.status"), equalTo("success"));
            assertThat(broken.getInt("lastResult.itemsFailed"), equalTo(2));
            assertThat(broken.getString("lastResult.errors[0].errorMessage"), containsString("not an object"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRunWhoseIndexerIsDeletedWritesNothingMore() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/slow", exchange -> {
            exchange.getRequestBody().readAllBytes();
            called.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"values\": [{\"recordId\": \"0\", \"data\": {}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            container();
            blob("one.txt", "text/plain", "a note");
            post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
            post("skillsets", """
                    {"name": "slow", "skills": [{"@odata.type": "#Microsoft.Skills.Custom.WebApiSkill",
                      "uri": "http://127.0.0.1:%d/slow", "inputs": [{"name": "text", "source": "/document/content"}],
                      "outputs": [{"name": "nothing"}]}]}""".formatted(server.getAddress().getPort()))
                    .then().statusCode(201);
            post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\","
                    + " \"skillsetName\": \"slow\"}").then().statusCode(201);
            assertThat(called.await(10, TimeUnit.SECONDS), equalTo(true));
            given().delete(BASE + "/indexers('ix')" + API).then().statusCode(204);
            release.countDown();
            // The run's batch was waiting on the skill; with its indexer gone, it writes nothing.
            Thread.sleep(300);
            assertThat(count("notes"), equalTo(0));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void serviceStatisticsCountTheIndexersDataSourcesAndSkillsets() {
        post("datasources", dataSource("blobs", "azureblob", STORAGE, "docs")).then().statusCode(201);
        post("skillsets", """
                {"name": "shapes", "skills": [{"@odata.type": "#Microsoft.Skills.Util.ShaperSkill",
                  "inputs": [{"name": "a", "source": "/document/content"}], "outputs": [{"name": "output"}]}]}""")
                .then().statusCode(201);
        post("indexers", "{\"name\": \"ix\", \"dataSourceName\": \"blobs\", \"targetIndexName\": \"notes\","
                + " \"disabled\": true}").then().statusCode(201);

        given().get(BASE + "/servicestats" + API).then().statusCode(200)
                .body("counters.indexersCount.usage", equalTo(1))
                .body("counters.dataSourcesCount.usage", equalTo(1))
                .body("counters.skillsetCount.usage", equalTo(1));
        given().delete(BASE + "/indexers('ix')" + API).then().statusCode(204);
        given().get(BASE + "/indexers" + API).then().statusCode(200).body("value", hasSize(0))
                .body("'@odata.context'", endsWith(BASE + "/$metadata#indexers"));
    }
}
