package io.floci.az.services.monitor;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@DisplayName("Monitor: metric alert rules")
class MonitorMetricAlertsTest {

    private static final String API = "?api-version=2018-03-01";
    private static final String SUBSCRIPTION = "/subscriptions/sub-ma";
    private static final String GROUP = SUBSCRIPTION + "/resourceGroups/rg-ma/providers/Microsoft.Insights/metricAlerts";
    private static final String STORAGE_ID =
        "/subscriptions/sub-ma/resourceGroups/rg-ma/providers/Microsoft.Storage/storageAccounts/stma";
    private static final String ISO_INSTANT = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z";

    /** The body azurerm's {@code azurerm_monitor_metric_alert} sends on create, with one static criterion. */
    private static final String AZURERM_BODY = "{\"location\":\"global\",\"tags\":{\"env\":\"test\"},"
        + "\"properties\":{\"enabled\":true,\"autoMitigate\":true,\"description\":\"Too many transactions\","
        + "\"severity\":3,\"evaluationFrequency\":\"PT1M\",\"windowSize\":\"PT5M\","
        + "\"scopes\":[\"" + STORAGE_ID + "\"],"
        + "\"criteria\":{\"odata.type\":\"Microsoft.Azure.Monitor.MultipleResourceMultipleMetricCriteria\","
        + "\"allOf\":[{\"criterionType\":\"StaticThresholdCriterion\",\"name\":\"Metric1\","
        + "\"metricNamespace\":\"Microsoft.Storage/storageAccounts\",\"metricName\":\"Transactions\","
        + "\"timeAggregation\":\"Total\",\"dimensions\":[{\"name\":\"ApiName\",\"operator\":\"Include\","
        + "\"values\":[\"*\"]}],\"operator\":\"GreaterThan\",\"threshold\":50,\"skipMetricValidation\":false}]},"
        + "\"actions\":[],\"targetResourceType\":\"Microsoft.Storage/storageAccounts\","
        + "\"targetResourceRegion\":\"eastus\"}}";

    /** The required members only, so the defaults show. */
    private static final String MINIMAL_BODY = "{\"location\":\"global\",\"properties\":{\"enabled\":true,"
        + "\"severity\":2,\"evaluationFrequency\":\"PT5M\",\"windowSize\":\"PT15M\","
        + "\"scopes\":[\"" + STORAGE_ID + "\"],"
        + "\"criteria\":{\"odata.type\":\"Microsoft.Azure.Monitor.SingleResourceMultipleMetricCriteria\","
        + "\"allOf\":[{\"criterionType\":\"StaticThresholdCriterion\",\"name\":\"c\",\"metricName\":\"Availability\","
        + "\"timeAggregation\":\"Average\",\"operator\":\"LessThan\",\"threshold\":99}]}}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void put(String name, String body) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(GROUP + "/" + name + API)
            .then().statusCode(200);
    }

    @Test
    void aRuleIsNotFoundUntilAPutCreatesIt() {
        given().when().get(GROUP + "/high-transactions" + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));

        given().contentType(ContentType.JSON).body(AZURERM_BODY)
            .when().put(GROUP + "/high-transactions" + API)
            .then().statusCode(200)
            .body("id", equalTo(GROUP + "/high-transactions"))
            .body("name", equalTo("high-transactions"))
            .body("type", equalTo("Microsoft.Insights/metricAlerts"))
            .body("location", equalTo("global"));
    }

    @Test
    void aRuleReadsBackWhatItWasSent() {
        put("high-transactions", AZURERM_BODY);

        given().when().get(GROUP + "/high-transactions" + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("test"))
            .body("properties.enabled", equalTo(true))
            .body("properties.autoMitigate", equalTo(true))
            .body("properties.description", equalTo("Too many transactions"))
            .body("properties.severity", equalTo(3))
            .body("properties.evaluationFrequency", equalTo("PT1M"))
            .body("properties.windowSize", equalTo("PT5M"))
            .body("properties.scopes", contains(STORAGE_ID))
            .body("properties.targetResourceType", equalTo("Microsoft.Storage/storageAccounts"))
            .body("properties.targetResourceRegion", equalTo("eastus"))
            .body("properties.criteria.'odata.type'",
                equalTo("Microsoft.Azure.Monitor.MultipleResourceMultipleMetricCriteria"))
            .body("properties.criteria.allOf[0].criterionType", equalTo("StaticThresholdCriterion"))
            .body("properties.criteria.allOf[0].metricName", equalTo("Transactions"))
            .body("properties.criteria.allOf[0].threshold", equalTo(50))
            .body("properties.criteria.allOf[0].dimensions[0].values", contains("*"))
            .body("properties.actions", hasSize(0))
            .body("properties.lastUpdatedTime", matchesPattern(ISO_INSTANT))
            .body("properties.isMigrated", equalTo(false));
    }

    @Test
    void aRuleIsGlobalWhateverLocationIsSent() {
        put("rule", MINIMAL_BODY.replace("\"location\":\"global\"", "\"location\":\"eastus\""));

        given().when().get(GROUP + "/rule" + API)
            .then().statusCode(200).body("location", equalTo("global"));
    }

    @Test
    void autoMitigateDefaultsToTrueAndTheReadOnlyMembersAreAzures() {
        put("rule", MINIMAL_BODY.replace("\"enabled\":true,",
            "\"enabled\":true,\"isMigrated\":true,\"lastUpdatedTime\":\"2000-01-01T00:00:00Z\","));

        given().when().get(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("properties.autoMitigate", equalTo(true))
            .body("properties.isMigrated", equalTo(false))
            .body("properties.lastUpdatedTime", not(equalTo("2000-01-01T00:00:00Z")))
            .body("tags", nullValue());
    }

    @Test
    void aSecondPutReplacesTheRule() {
        put("rule", AZURERM_BODY);
        put("rule", MINIMAL_BODY);

        given().when().get(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("tags", nullValue())
            .body("properties.severity", equalTo(2))
            .body("properties.description", nullValue())
            .body("properties.criteria.'odata.type'",
                equalTo("Microsoft.Azure.Monitor.SingleResourceMultipleMetricCriteria"));
    }

    @Test
    void aPatchChangesWhatItSendsAndKeepsTheRest() {
        put("rule", AZURERM_BODY);

        given().contentType(ContentType.JSON)
            .body("{\"tags\":{\"team\":\"ops\"},\"properties\":{\"enabled\":false,\"severity\":1}}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("tags.team", equalTo("ops"))
            .body("tags.env", nullValue())
            .body("properties.enabled", equalTo(false))
            .body("properties.severity", equalTo(1))
            .body("properties.windowSize", equalTo("PT5M"))
            .body("properties.criteria.allOf[0].metricName", equalTo("Transactions"));

        given().contentType(ContentType.JSON).body("{\"properties\":{\"description\":\"quiet\"}}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("tags.team", equalTo("ops"))
            .body("properties.description", equalTo("quiet"));
    }

    @Test
    void aPatchOfAMissingRuleIsNotFound() {
        given().contentType(ContentType.JSON).body("{\"properties\":{\"enabled\":false}}")
            .when().patch(GROUP + "/missing" + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void rulesAreListedByResourceGroupAndBySubscription() {
        put("one", AZURERM_BODY);
        put("two", MINIMAL_BODY);
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(SUBSCRIPTION + "/resourceGroups/rg-other/providers/Microsoft.Insights/metricAlerts/three" + API)
            .then().statusCode(200);

        given().when().get(GROUP + API)
            .then().statusCode(200).body("value.name", containsInAnyOrder("one", "two"));
        given().when().get(SUBSCRIPTION + "/providers/Microsoft.Insights/metricAlerts" + API)
            .then().statusCode(200).body("value.name", containsInAnyOrder("one", "two", "three"));
    }

    @Test
    void aDeleteRemovesTheRuleAndADeleteOfNothingAnswers204() {
        put("rule", AZURERM_BODY);

        given().when().delete(GROUP + "/rule" + API).then().statusCode(200);
        given().when().get(GROUP + "/rule" + API).then().statusCode(404);
        given().when().delete(GROUP + "/rule" + API).then().statusCode(204);
    }

    @Test
    void aPutMissingARequiredMemberIsRefused() {
        given().contentType(ContentType.JSON)
            .body(MINIMAL_BODY.replace("\"windowSize\":\"PT15M\",", ""))
            .when().put(GROUP + "/rule" + API)
            .then().statusCode(400)
            .body("error.code", equalTo("BadRequest"))
            .body("error.message", equalTo("The property 'windowSize' is required."));
        given().when().get(GROUP + "/rule" + API).then().statusCode(404);
    }

    @Test
    void aPutWithAnInvalidSeverityScopesOrCriteriaIsRefused() {
        given().contentType(ContentType.JSON).body(MINIMAL_BODY.replace("\"severity\":2", "\"severity\":5"))
            .when().put(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        given().contentType(ContentType.JSON)
            .body(MINIMAL_BODY.replace("\"scopes\":[\"" + STORAGE_ID + "\"]", "\"scopes\":[]"))
            .when().put(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        given().contentType(ContentType.JSON)
            .body(MINIMAL_BODY.replace("\"odata.type\":\"Microsoft.Azure.Monitor.SingleResourceMultipleMetricCriteria\",",
                ""))
            .when().put(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.code", equalTo("BadRequest"));
    }

    @Test
    void aSeverityThatIsNotAWholeNumberFromZeroToFourIsRefused() {
        for (String severity : List.of("2.5", "-1", "4294967298", "\"2\"")) {
            given().contentType(ContentType.JSON).body(MINIMAL_BODY.replace("\"severity\":2", "\"severity\":" + severity))
                .when().put(GROUP + "/rule" + API)
                .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        }
        given().when().get(GROUP + "/rule" + API).then().statusCode(404);
    }

    @Test
    void anInvalidPatchLeavesTheRuleAsItWas() {
        put("rule", AZURERM_BODY);

        given().contentType(ContentType.JSON).body("{\"properties\":{\"severity\":2.5,\"description\":\"changed\"}}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        given().when().get(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("properties.severity", equalTo(3))
            .body("properties.description", equalTo("Too many transactions"));
    }

    @Test
    void requiredMembersOfTheWrongTypeAreRefused() {
        List<String> invalid = List.of(
            MINIMAL_BODY.replace("\"enabled\":true", "\"enabled\":\"yes\""),
            MINIMAL_BODY.replace("\"evaluationFrequency\":\"PT5M\"", "\"evaluationFrequency\":5"),
            MINIMAL_BODY.replace("\"windowSize\":\"PT15M\"", "\"windowSize\":\"15 minutes\""),
            MINIMAL_BODY.replace("\"scopes\":[\"" + STORAGE_ID + "\"]", "\"scopes\":[{\"id\":\"x\"}]"),
            MINIMAL_BODY.replace("\"scopes\":[\"" + STORAGE_ID + "\"]", "\"scopes\":[\" \"]"),
            MINIMAL_BODY.replace("\"odata.type\":\"Microsoft.Azure.Monitor.SingleResourceMultipleMetricCriteria\"",
                "\"odata.type\":7"));
        for (String body : invalid) {
            given().contentType(ContentType.JSON).body(body)
                .when().put(GROUP + "/rule" + API)
                .then().statusCode(400).body("error.code", equalTo("BadRequest"));
        }
        given().when().get(GROUP + "/rule" + API).then().statusCode(404);
    }

    @Test
    void propertiesOrTagsThatAreNotObjectsAreRefused() {
        given().contentType(ContentType.JSON).body(MINIMAL_BODY.replace("{\"location\":\"global\",",
                "{\"location\":\"global\",\"tags\":[\"env\"],"))
            .when().put(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.message", equalTo("The property 'tags' must be an object."));

        put("rule", AZURERM_BODY);
        String updated = given().when().get(GROUP + "/rule" + API).then().statusCode(200)
            .extract().path("properties.lastUpdatedTime");
        given().contentType(ContentType.JSON).body("{\"properties\":[],\"tags\":[]}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.message", equalTo("The property 'properties' must be an object."));
        given().contentType(ContentType.JSON).body("{\"tags\":\"none\"}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(400).body("error.message", equalTo("The property 'tags' must be an object."));
        given().when().get(GROUP + "/rule" + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("test"))
            .body("properties.lastUpdatedTime", equalTo(updated));
    }

    @Test
    void aPatchWithEmptyTagsClearsThem() {
        put("rule", AZURERM_BODY);

        given().contentType(ContentType.JSON).body("{\"tags\":{}}")
            .when().patch(GROUP + "/rule" + API)
            .then().statusCode(200).body("tags.size()", equalTo(0));
    }

    @Test
    void aRulesStatusIsNotServed() {
        put("rule", AZURERM_BODY);

        given().when().get(GROUP + "/rule/status" + API).then().statusCode(404);
    }
}
