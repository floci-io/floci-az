package io.floci.az.services.monitor;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Log Analytics queries over ingested records: the operators, the response's types, the schema and the errors. */
@QuarkusTest
class LogAnalyticsQueryTest {

    private static final String RG = "/subscriptions/sub-la-query/resourceGroups/rg-la-query/providers/";
    private static final String WORKSPACE = RG + "Microsoft.OperationalInsights/workspaces/ws-la-query";
    private static final Instant HOUR = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS);

    private String customerId;

    @BeforeEach
    void workspaceWithRecords() {
        given().post("/_floci/state/reset").then().statusCode(200);
        customerId = given().contentType(ContentType.JSON).body(Map.of("location", "eastus")).when().put(WORKSPACE)
            .then().statusCode(201).extract().path("properties.customerId");
    }

    @Test
    void summarizeExtendOrderAndScalarFunctionsRunOverIngestedRecords() {
        declareRequests(Map.of());
        ingestRequests();

        JsonPath result = query("""
            Requests_CL
            | where Path startswith "/api" and isnotnull(Seconds)
            | extend Failed = Status >= 500, Area = tostring(split(Path, "/")[2])
            | summarize Calls = count(), countif(Failed), avg(Seconds), max(Status) by bin(TimeGenerated, 1h), Area
            | order by Calls desc, Area asc""");

        assertEquals("TimeGenerated:datetime, Area:string, Calls:long, countif_Failed:long, avg_Seconds:real, "
            + "max_Status:int", schema(result));
        assertEquals(List.of(
            List.of(HOUR.toString(), "orders", 2, 1, 1.0f, 503),
            List.of(HOUR.toString(), "users", 1, 0, 0.25f, 200)), rows(result));
    }

    @Test
    void declaredColumnsAreTypedWithoutRowsAndOthersAreAnError() {
        declareRequests(Map.of());

        JsonPath empty = query("Requests_CL | project-away TenantId, Type");
        assertEquals("TimeGenerated:datetime, Path:string, Status:int, Seconds:real, Tags:dynamic", schema(empty));
        assertEquals(List.of(), rows(empty));
        assertEquals(List.of(List.of(0)), rows(query("Requests_CL | count")));

        post(Map.of("query", "Requests_CL | where Stat == 200")).statusCode(400)
            .body("error.code", equalTo("BadArgumentError"))
            .body("error.message", equalTo("The request had some invalid properties"))
            .body("error.innererror.code", equalTo("SemanticError"))
            .body("error.innererror.innererror.message", containsString("'Stat'"));
    }

    @Test
    void standardColumnsAreKnownAndTheUnderscoredOnesShowOnlyWhenNamed() {
        declareRequests(Map.of());
        ingestRequests();

        JsonPath all = query("Requests_CL | take 1");
        assertEquals("TimeGenerated:datetime, Path:string, Status:int, Seconds:real, Tags:dynamic, TenantId:string, "
            + "Type:string", schema(all));
        JsonPath named = query("Requests_CL | where isempty(_ResourceId) | take 1 "
            + "| project TenantId, Type, _IsBillable, _ResourceId");
        assertEquals("TenantId:string, Type:string, _IsBillable:bool, _ResourceId:string", schema(named));
        assertEquals(List.of(Arrays.asList(customerId, "Requests_CL", null, "")), rows(named));
    }

    @Test
    void aRecordAddsNoColumnToADeclaredSchema() {
        declareRequests(Map.of());
        ingest("requests", "Custom-Requests_CL", List.of(Map.of("Path", "/", "Extra", 1, "_ResourceId", "/vm")));

        assertEquals("TimeGenerated:datetime, Path:string, Status:int, Seconds:real, Tags:dynamic, TenantId:string, "
            + "Type:string", schema(query("Requests_CL")));
        assertEquals(List.of(List.of("/vm")), rows(query("Requests_CL | project _ResourceId")));
        post(Map.of("query", "Requests_CL | project Extra")).statusCode(400);
    }

    @Test
    void onlyTheFirstWorkspaceOfARuleHasItsSchema() {
        rule("second", Map.of("streamDeclarations", Map.of("Custom-Second_CL",
            Map.of("columns", List.of(Map.of("name", "Level", "type", "int"))))), WORKSPACE + "-other", WORKSPACE);

        assertEquals("Level:string", schema(query("Second_CL | where Level == 'Error' | project Level")));
    }

    @Test
    void withoutADeclaredSchemaAColumnNoRecordHasIsEmptyInsteadOfAnError() {
        rule("plain", Map.of());
        ingest("plain", "Custom-Plain_CL", List.of(Map.of("Level", "Error", "Value", 3), Map.of("Level", "Info")));

        assertEquals(List.of(Arrays.asList("Error", 3, ""), Arrays.asList("Info", null, "")),
            rows(query("Plain_CL | project Level, Value, Computer | order by Level asc")));
        assertEquals(List.of(), rows(query("Plain_CL | where Computer == 'vm-1' or Duration > 5")));
        post(Map.of("query", "Plain_CL | where level == 'Error'")).statusCode(400)
            .body("error.innererror.innererror.message", containsString("Did you mean 'Level'"));
    }

    @Test
    void aTransformedStreamLeavesTheSchemaOfItsTableOpen() {
        declareRequests(Map.of("dataFlows", List.of(Map.of("streams", List.of("Custom-Requests_CL"),
            "destinations", List.of("la"), "transformKql", "source | extend Region = 'eu'"))));
        ingestRequests();

        assertEquals(List.of(), rows(query("Requests_CL | where Region == 'eu'")));
    }

    @Test
    void aTableWithoutAnyRecordAnswersNoRows() {
        JsonPath result = query("NeverIngested_CL | where Level == 'Error' | summarize count() by Level");

        assertEquals("Level:string, count_:long", schema(result));
        assertEquals(List.of(), rows(result));
    }

    @Test
    void joinAndUnionReadSeveralTables() {
        declareRequests(Map.of());
        ingestRequests();
        ingest("requests", "Custom-Owners_CL", List.of(Map.of("Path", "/api/orders", "Owner", "ana")));

        JsonPath joined = query("Requests_CL | where Status == 503 "
            + "| join kind=leftouter (Owners_CL | project Path, Owner) on Path | project Path, Status, Owner, Path1");
        assertEquals(List.of(List.of("/api/orders", 503, "ana", "/api/orders")), rows(joined));
        assertEquals(List.of(List.of("Owners_CL", 1), List.of("Requests_CL", 4)),
            rows(query("union Requests_CL, Owners_CL | summarize count() by Type | sort by Type asc")));
    }

    @Test
    void theTimespanAppliesToEveryTableAndToBothPlacesItIsGivenIn() {
        declareRequests(Map.of());
        ingestRequests();
        ingest("requests", "Custom-Owners_CL", List.of(
            Map.of("TimeGenerated", "2020-01-01T10:00:00Z", "Path", "/api/orders", "Owner", "old")));
        String both = "union Requests_CL, Owners_CL | count";

        assertEquals(List.of(List.of(4)), rows(post(Map.of("query", both, "timespan", "P1D"))));
        assertEquals(List.of(List.of(1)), rows(post(Map.of("query", both, "timespan", "2020-01-01/2020-01-02"))));
        assertEquals(List.of(List.of(0)), rows(given().contentType(ContentType.JSON).queryParam("timespan", "P1D")
            .body(Map.of("query", both, "timespan", "2020-01-01/2020-01-02"))
            .when().post("/v1/workspaces/{id}/query", customerId).then().statusCode(200)));
        for (Object invalid : List.of("last week", 7)) {
            post(Map.of("query", both, "timespan", invalid)).statusCode(400)
                .body("error.code", equalTo("BadArgumentError"));
        }
    }

    @Test
    void aGetRequestCarriesTheQueryInItsUrl() {
        declareRequests(Map.of());
        ingestRequests();

        given().queryParam("query", "Requests_CL | summarize count() by Status | top 1 by count_")
            .queryParam("timespan", "PT12H")
            .when().get("/v1/workspaces/{id}/query", customerId).then().statusCode(200)
            .body("tables[0].name", equalTo("PrimaryResult")).body("tables[0].rows[0]", equalTo(List.of(200, 3)));
    }

    @Test
    void aQueryThatDoesNotParseOrIsMissingAnswersTheDocumentedError() {
        post(Map.of("query", "Requests_CL | summarise count()")).statusCode(400)
            .body("error.code", equalTo("BadArgumentError"))
            .body("error.innererror.code", equalTo("SyntaxError"))
            .body("error.innererror.message", equalTo("Syntax Error"));
        post(Map.of("timespan", "P1D")).statusCode(400).body("error.code", equalTo("BadArgumentError"));
        for (Object workspaces : List.of(List.of("other"), "other")) {
            post(Map.of("query", "Requests_CL | count", "workspaces", workspaces)).statusCode(400)
                .body("error.code", equalTo("BadArgumentError"));
        }
    }

    @Test
    void azureActivityHasItsColumnsBeforeItsFirstEntry() {
        assertEquals("OperationNameValue:string, count_:long",
            schema(query("AzureActivity | where Properties_d.entity != '' | summarize count() by OperationNameValue")));
        post(Map.of("query", "AzureActivity | project Nothing")).statusCode(400)
            .body("error.innererror.code", equalTo("SemanticError"));
    }

    private void declareRequests(Map<String, Object> more) {
        Map<String, Object> properties = new LinkedHashMap<>(more);
        properties.put("streamDeclarations", Map.of("Custom-Requests_CL", Map.of("columns", List.of(
            Map.of("name", "TimeGenerated", "type", "datetime"), Map.of("name", "Path", "type", "string"),
            Map.of("name", "Status", "type", "int"), Map.of("name", "Seconds", "type", "real"),
            Map.of("name", "Tags", "type", "dynamic")))));
        rule("requests", properties);
    }

    private static void rule(String name, Map<String, Object> more) {
        rule(name, more, WORKSPACE);
    }

    private static void rule(String name, Map<String, Object> more, String... workspaces) {
        Map<String, Object> properties = new LinkedHashMap<>(more);
        properties.put("destinations", Map.of("logAnalytics",
            Arrays.stream(workspaces).map(id -> Map.of("name", "la", "workspaceResourceId", id)).toList()));
        given().contentType(ContentType.JSON).body(Map.of("location", "eastus", "properties", properties))
            .when().put(RG + "Microsoft.Insights/dataCollectionRules/" + name).then().statusCode(201);
    }

    private static void ingestRequests() {
        ingest("requests", "Custom-Requests_CL", List.of(
            request(5, "/api/orders", 200, 1.5, Map.of("zone", "a")), request(10, "/api/orders", 503, 0.5, Map.of()),
            request(15, "/api/users", 200, 0.25, Map.of()), request(20, "/health", 200, 0.01, Map.of())));
    }

    private static Map<String, Object> request(int minute, String path, int status, double seconds,
                                               Map<String, Object> tags) {
        return Map.of("TimeGenerated", HOUR.plus(minute, ChronoUnit.MINUTES).toString(), "Path", path, "Status", status,
            "Seconds", seconds, "Tags", tags);
    }

    private static void ingest(String rule, String stream, List<Map<String, Object>> records) {
        String immutableId = given().when().get(RG + "Microsoft.Insights/dataCollectionRules/" + rule)
            .then().statusCode(200).extract().path("properties.immutableId");
        given().contentType(ContentType.JSON).body(records)
            .when().post("/dataCollectionRules/{rule}/streams/{stream}", immutableId, stream).then().statusCode(204);
    }

    private JsonPath query(String query) {
        return post(Map.of("query", query)).statusCode(200).body("tables", hasSize(1)).extract().jsonPath();
    }

    private ValidatableResponse post(Map<String, Object> body) {
        return given().contentType(ContentType.JSON).body(body)
            .when().post("/v1/workspaces/{id}/query", customerId).then();
    }

    private static String schema(JsonPath result) {
        List<Map<String, String>> columns = result.getList("tables[0].columns");
        return String.join(", ",
            columns.stream().map(column -> column.get("name") + ":" + column.get("type")).toList());
    }

    private static List<List<Object>> rows(ValidatableResponse response) {
        return rows(response.statusCode(200).extract().jsonPath());
    }

    private static List<List<Object>> rows(JsonPath result) {
        return result.getList("tables[0].rows");
    }
}
