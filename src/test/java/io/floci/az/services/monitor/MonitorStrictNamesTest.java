package io.floci.az.services.monitor;

import io.floci.az.testing.StrictNamesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
@TestProfile(StrictNamesProfile.class)
@DisplayName("Monitor: parity-overrides.strict-names refuses a workspace, metric alert or action group name outside Azure's rule")
class MonitorStrictNamesTest {

    private static final String BASE =
        "/subscriptions/sub-names/resourceGroups/rg/providers/Microsoft.OperationalInsights/workspaces/";
    private static final String API = "?api-version=2025-07-01";
    private static final String BODY = "{\"location\":\"eastus\"}";
    private static final String ALERTS =
        "/subscriptions/sub-names/resourceGroups/rg/providers/Microsoft.Insights/metricAlerts/";
    private static final String ALERT_API = "?api-version=2018-03-01";
    private static final String ALERT_BODY = "{\"location\":\"global\",\"properties\":{\"enabled\":true,"
        + "\"severity\":2,\"evaluationFrequency\":\"PT5M\",\"windowSize\":\"PT15M\","
        + "\"scopes\":[\"/subscriptions/sub-names/resourceGroups/rg/providers/Microsoft.Storage/storageAccounts/st\"],"
        + "\"criteria\":{\"odata.type\":\"Microsoft.Azure.Monitor.MultipleResourceMultipleMetricCriteria\","
        + "\"allOf\":[]}}}";
    private static final String GROUPS =
        "/subscriptions/sub-names/resourceGroups/rg/providers/Microsoft.Insights/actionGroups/";
    private static final String GROUP_API = "?api-version=2023-01-01";
    private static final String GROUP_BODY =
        "{\"location\":\"global\",\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true}}";

    @Test
    void aNameOutsideTheRuleIsRefusedBeforeTheHandler() {
        for (String bad : new String[] {"abc", "-logs", "logs-", "log_s", "x".repeat(64)}) {
            given().contentType("application/json").body(BODY).when().put(BASE + bad + API)
                .then().statusCode(400).body("error.code", equalTo("InvalidResourceName"));
        }
        given().contentType("application/json").body(BODY).when().put(BASE + "Logs-1" + API)
            .then().statusCode(201).body("error.code", not(equalTo("InvalidResourceName")));
    }

    @Test
    void aMetricAlertNameOutsideTheRuleIsRefusedBeforeTheHandler() {
        for (String bad : new String[] {"high*cpu", "high+cpu", "high:cpu", "high@cpu", "high%cpu", "alert.",
            "alert ", "x".repeat(261)}) {
            given().contentType("application/json").body(ALERT_BODY).when().put(ALERTS + bad + ALERT_API)
                .then().statusCode(400).body("error.code", equalTo("InvalidResourceName"));
        }
        given().contentType("application/json").body(ALERT_BODY).when().put(ALERTS + "High CPU (prod)_1" + ALERT_API)
            .then().statusCode(200).body("name", equalTo("High CPU (prod)_1"));
    }

    @Test
    void anActionGroupNameOutsideTheRuleIsRefusedBeforeTheHandler() {
        for (String bad : new String[] {"ops:team", "ops+team", "ops&team", "ops%team", "ops<team>", "group.",
            "group ", "x".repeat(261)}) {
            given().contentType("application/json").body(GROUP_BODY).when().put(GROUPS + bad + GROUP_API)
                .then().statusCode(400).body("error.code", equalTo("InvalidResourceName"));
        }
        given().contentType("application/json").body(GROUP_BODY).when().put(GROUPS + "ops@team*1 (prod)" + GROUP_API)
            .then().statusCode(201).body("name", equalTo("ops@team*1 (prod)"));
    }
}
