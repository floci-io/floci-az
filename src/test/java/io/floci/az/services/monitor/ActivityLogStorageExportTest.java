package io.floci.az.services.monitor;

import io.floci.az.core.JacksonConfig;
import io.floci.az.services.monitor.activitylog.ActivityLog;
import io.floci.az.services.monitor.activitylog.ActivityLogEvent;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.isOneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@DisplayName("Monitor: the Activity Log exported through a subscription diagnostic setting to a storage account")
class ActivityLogStorageExportTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SUB_ID = "00000000-0000-0000-0000-00000000abcd";
    private static final String SUB = "/subscriptions/" + SUB_ID;
    private static final String RG = SUB + "/resourceGroups/rg-blob-export";
    private static final String ACCOUNT = "saactivitylog";
    private static final String SA = RG + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final String SETTING = SUB + "/providers/Microsoft.Insights/diagnosticSettings/to-storage";

    @Inject
    ActivityLog activityLog;

    @BeforeEach
    void reset() {
        given().when().post("/_admin/reset").then().statusCode(204);
        given().contentType("application/json").body("{\"location\": \"eastus\"}")
                .when().put(RG + "?api-version=2021-04-01").then().statusCode(isOneOf(200, 201));
    }

    private static void setting(String category) {
        setting(SA, category);
    }

    private static void setting(String storageAccountId, String category) {
        given().contentType("application/json")
                .body("{\"properties\": {\"storageAccountId\": \"" + storageAccountId
                        + "\", \"logs\": [{\"category\": \"" + category + "\", \"enabled\": true}]}}")
                .when().put(SETTING + "?api-version=2021-05-01-preview").then().statusCode(200);
    }

    private static void write(String name, String correlationId) {
        given().header("x-ms-correlation-request-id", correlationId).contentType("application/json")
                .body("{\"location\": \"eastus\", \"kind\": \"StorageV2\", \"sku\": {\"name\": \"Standard_LRS\"}}")
                .when().put(RG + "/providers/Microsoft.Storage/storageAccounts/" + name + "?api-version=2023-01-01")
                .then().statusCode(isOneOf(200, 201));
    }

    private static List<JsonNode> lines(String body) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (!line.isBlank()) {
                out.add(MAPPER.readTree(line));
            }
        }
        return out;
    }

    @Test
    void entriesAreAppendedAsJsonLinesToTheHourlyAppendBlob() throws Exception {
        setting("Administrative");
        // The account the setting writes to, created first: its own write is exported too.
        write(ACCOUNT, "corr-account");
        write("sablobtarget", "corr-target");

        String hourPrefix = ActivityLogStorageExport.blobName(SUB_ID, Instant.now());
        assertTrue(hourPrefix.startsWith("resourceId=/SUBSCRIPTIONS/00000000-0000-0000-0000-00000000ABCD/y="),
                "the subscription id is uppercased in the path: " + hourPrefix);
        assertTrue(hourPrefix.endsWith("/m=00/PT1H.json"));

        List<JsonNode> target = exported("corr-target");
        assertEquals(2, target.size(), "one line per entry, the start and the success");
        JsonNode success = target.stream().filter(r -> "Success".equals(r.path("resultType").asString())).findFirst()
                .orElseThrow();
        assertEquals("MICROSOFT.STORAGE/STORAGEACCOUNTS/WRITE", success.path("operationName").asString());
        assertEquals((RG + "/providers/Microsoft.Storage/storageAccounts/sablobtarget").toUpperCase(),
                success.path("resourceId").asString());
        assertEquals("Administrative", success.path("category").asString());
        assertTrue(success.path("properties").has("hierarchy"));
    }

    @Test
    void theEntriesOfAWriteAcrossAnHourAreEachInTheBlobOfTheirOwnHour() throws Exception {
        setting("Administrative");
        Instant start = Instant.parse("2026-12-17T10:59:59.900Z");
        Instant end = Instant.parse("2026-12-17T11:00:00.100Z");
        activityLog.record(entry("BeginRequest", "Started", start));
        activityLog.record(entry("EndRequest", "Succeeded", end));

        List<JsonNode> target = exported("corr-hour");
        assertEquals(2, target.size(), "the start and the success, read across both hourly blobs");
        assertEquals(List.of(start, end), target.stream().map(r -> Instant.parse(r.path("time").asString())).sorted()
                .toList());
        // The paths are written out rather than built with blobName, so a path that loses the hour fails here.
        String day = "resourceId=/SUBSCRIPTIONS/" + SUB_ID.toUpperCase(Locale.ROOT) + "/y=2026/m=12/d=17/";
        assertEquals(List.of(start), times(day + "h=10/m=00/PT1H.json", "corr-hour"));
        assertEquals(List.of(end), times(day + "h=11/m=00/PT1H.json", "corr-hour"));
    }

    /** The times of {@code correlationId}'s records in the blob {@code blobName}. */
    private static List<Instant> times(String blobName, String correlationId) throws Exception {
        Response blob = given().when().get("/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER + "/" + blobName);
        assertEquals(200, blob.statusCode(), blobName);
        return lines(blob.asString()).stream().filter(r -> correlationId.equals(r.path("correlationId").asString()))
                .map(r -> Instant.parse(r.path("time").asString())).toList();
    }

    private static ActivityLogEvent entry(String eventName, String status, Instant time) {
        String resource = RG + "/providers/Microsoft.Storage/storageAccounts/sahour";
        return new ActivityLogEvent("data-hour-" + eventName, "op-hour", "corr-hour", time, time, "Administrative",
                eventName, "Microsoft.Storage/storageAccounts/write", "Informational", status,
                "EndRequest".equals(eventName) ? "Created" : "", null, Map.of(),
                "Microsoft.Storage/storageAccounts/write", resource, "PUT", resource, null, null, resource,
                "Microsoft.Storage/storageAccounts", "Microsoft.Storage", "rg-blob-export", SUB_ID, null, Map.of());
    }

    /** The exported records of {@code correlationId} in the setting's account. */
    private static List<JsonNode> exported(String correlationId) throws Exception {
        String listing = given().queryParam("restype", "container").queryParam("comp", "list")
                .when().get("/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER).then().statusCode(200)
                .extract().asString();
        assertTrue(listing.contains("<Name>resourceId=/SUBSCRIPTIONS/" + SUB_ID.toUpperCase()), listing);
        assertTrue(listing.contains("AppendBlob"), "the blob is an append blob: " + listing);

        // The entries of one write may fall on either side of an hour: every hourly blob is read, and each record is
        // checked to be in the blob of its own hour.
        List<JsonNode> target = new ArrayList<>();
        Matcher names = Pattern.compile("<Name>(resourceId=[^<]+)</Name>").matcher(listing);
        while (names.find()) {
            String blobName = names.group(1);
            Response blob = given().when()
                    .get("/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER + "/" + blobName);
            assertEquals(200, blob.statusCode());
            assertEquals("AppendBlob", blob.header("x-ms-blob-type"));
            assertTrue(!blob.asString().startsWith("{\"records\""), "no records wrapper");
            for (JsonNode record : lines(blob.asString())) {
                assertEquals(ActivityLogStorageExport.blobName(SUB_ID, Instant.parse(record.path("time").asString())),
                        blobName, "a record is in the blob of its own hour");
                if (correlationId.equals(record.path("correlationId").asString())) {
                    target.add(record);
                }
            }
        }
        return target;
    }

    @Test
    void anUppercasedStorageAccountIdWritesToTheAccount() {
        // ARM ids are case-insensitive, and an account name is lowercase letters and digits only.
        setting(SA.toUpperCase(Locale.ROOT), "Administrative");
        write(ACCOUNT, "corr-upper");

        String listing = given().queryParam("restype", "container").queryParam("comp", "list")
                .when().get("/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER).then().statusCode(200)
                .extract().asString();
        assertTrue(listing.contains("<Name>resourceId=/SUBSCRIPTIONS/" + SUB_ID.toUpperCase(Locale.ROOT)), listing);
    }

    @Test
    void aSettingThatDoesNotTakeTheCategoryWritesNothing() {
        setting("Policy");
        write("sanothing", "corr-nothing");
        given().queryParam("restype", "container")
                .when().get("/" + ACCOUNT + "/" + ActivityLogStorageExport.CONTAINER).then().statusCode(404);
    }
}
