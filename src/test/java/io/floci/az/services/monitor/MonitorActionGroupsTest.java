package io.floci.az.services.monitor;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@DisplayName("Monitor: action groups")
class MonitorActionGroupsTest {

    private static final String API = "?api-version=2023-01-01";
    private static final String SUBSCRIPTION = "/subscriptions/sub-ag";
    private static final String GROUP = SUBSCRIPTION + "/resourceGroups/rg-ag/providers/Microsoft.Insights/actionGroups";
    private static final String[] RECEIVER_LISTS = {"emailReceivers", "smsReceivers", "webhookReceivers",
        "itsmReceivers", "azureAppPushReceivers", "automationRunbookReceivers", "voiceReceivers", "logicAppReceivers",
        "azureFunctionReceivers", "armRoleReceivers", "eventHubReceivers"};

    /** The body azurerm's {@code azurerm_monitor_action_group} sends on create, with one receiver of each kind. */
    private static final String AZURERM_BODY = "{\"location\":\"global\",\"tags\":{\"env\":\"test\"},"
        + "\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true,"
        + "\"emailReceivers\":[{\"name\":\"oncall\",\"emailAddress\":\"oncall@example.com\","
        + "\"useCommonAlertSchema\":true}],"
        + "\"smsReceivers\":[{\"name\":\"sms\",\"countryCode\":\"1\",\"phoneNumber\":\"5555550100\"}],"
        + "\"webhookReceivers\":[{\"name\":\"hook\",\"serviceUri\":\"https://example.com/hook\","
        + "\"useCommonAlertSchema\":false,\"useAadAuth\":false}],"
        + "\"itsmReceivers\":[],\"azureAppPushReceivers\":[{\"name\":\"push\",\"emailAddress\":\"push@example.com\"}],"
        + "\"automationRunbookReceivers\":[],"
        + "\"voiceReceivers\":[{\"name\":\"voice\",\"countryCode\":\"1\",\"phoneNumber\":\"5555550101\"}],"
        + "\"logicAppReceivers\":[],\"azureFunctionReceivers\":[],"
        + "\"armRoleReceivers\":[{\"name\":\"owners\",\"roleId\":\"8e3af657-a8ff-443c-a75c-2fe8c4bcb635\","
        + "\"useCommonAlertSchema\":true}],"
        + "\"eventHubReceivers\":[]}}";

    /** The required members only, so the receiver lists Azure fills in show. */
    private static final String MINIMAL_BODY =
        "{\"location\":\"global\",\"properties\":{\"groupShortName\":\"min\",\"enabled\":true}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void put(String name, String body, int status) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(GROUP + "/" + name + API)
            .then().statusCode(status);
    }

    private static void refused(String body, String code, String message) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(GROUP + "/bad" + API)
            .then().statusCode(400)
            .body("error.code", equalTo(code))
            .body("error.message", equalTo(message));
    }

    @Test
    void aGroupIsNotFoundUntilAPutCreatesIt() {
        given().when().get(GROUP + "/ops" + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", equalTo("The Resource 'Microsoft.Insights/actionGroups/ops' under resource group "
                + "'rg-ag' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix"));

        put("ops", AZURERM_BODY, 201);

        given().when().get(GROUP + "/ops" + API).then().statusCode(200);
    }

    @Test
    void aGroupReadsBackWhatItWasSent() {
        given().contentType(ContentType.JSON).body(AZURERM_BODY)
            .when().put(GROUP + "/ops" + API)
            .then().statusCode(201)
            .body("id", equalTo(GROUP + "/ops"))
            .body("name", equalTo("ops"))
            .body("type", equalTo("Microsoft.Insights/ActionGroups"))
            .body("location", equalTo("global"))
            .body("tags.env", equalTo("test"))
            .body("properties.groupShortName", equalTo("ops"))
            .body("properties.enabled", equalTo(true));

        given().when().get(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.emailReceivers[0].emailAddress", equalTo("oncall@example.com"))
            .body("properties.emailReceivers[0].useCommonAlertSchema", equalTo(true))
            .body("properties.smsReceivers[0].phoneNumber", equalTo("5555550100"))
            .body("properties.webhookReceivers[0].serviceUri", equalTo("https://example.com/hook"))
            .body("properties.azureAppPushReceivers[0].emailAddress", equalTo("push@example.com"))
            .body("properties.voiceReceivers[0].phoneNumber", equalTo("5555550101"))
            .body("properties.armRoleReceivers[0].roleId", equalTo("8e3af657-a8ff-443c-a75c-2fe8c4bcb635"));
    }

    @Test
    void everyReceiverListIsAnsweredAndEmailAndSmsReceiversAreEnabled() {
        put("min", MINIMAL_BODY, 201);
        for (String list : RECEIVER_LISTS) {
            given().when().get(GROUP + "/min" + API)
                .then().statusCode(200)
                .body("properties." + list, empty());
        }

        String sentStatus = AZURERM_BODY.replace("\"useCommonAlertSchema\":true}],\"smsReceivers\"",
                "\"useCommonAlertSchema\":true,\"status\":\"Disabled\"}],\"smsReceivers\"")
            .replace("\"useAadAuth\":false}]", "\"useAadAuth\":false,\"status\":\"Enabled\"}]")
            .replace("\"phoneNumber\":\"5555550101\"}]", "\"phoneNumber\":\"5555550101\",\"status\":\"Disabled\"}]");
        put("ops", sentStatus, 201);
        given().when().get(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.emailReceivers[0].status", equalTo("Enabled"))
            .body("properties.smsReceivers[0].status", equalTo("Enabled"))
            .body("properties.webhookReceivers[0]", not(hasKey("status")))
            .body("properties.voiceReceivers[0]", not(hasKey("status")));
    }

    @Test
    void aRegionalGroupKeepsItsLocation() {
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"swedencentral\",\"properties\":{\"groupShortName\":\"eu\",\"enabled\":true}}")
            .when().put(GROUP + "/eu" + API)
            .then().statusCode(201)
            .body("location", equalTo("swedencentral"));
    }

    @Test
    void aSecondPutReplacesTheGroup() {
        put("ops", AZURERM_BODY, 201);

        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.groupShortName", equalTo("min"))
            .body("properties.emailReceivers", empty())
            .body("tags", nullValue());
    }

    @Test
    void aPatchChangesEnabledAndTagsOnly() {
        put("ops", AZURERM_BODY, 201);

        given().contentType(ContentType.JSON)
            .body("{\"tags\":{\"team\":\"sre\"},\"properties\":{\"enabled\":false,\"groupShortName\":\"other\"}}")
            .when().patch(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.enabled", equalTo(false))
            .body("properties.groupShortName", equalTo("ops"))
            .body("properties.emailReceivers", hasSize(1))
            .body("tags.team", equalTo("sre"))
            .body("tags.env", nullValue());

        given().contentType(ContentType.JSON).body("{\"properties\":{\"enabled\":true}}")
            .when().patch(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.enabled", equalTo(true))
            .body("tags.team", equalTo("sre"));
    }

    @Test
    void anInvalidPatchIsRefusedAndAPatchOfAMissingGroupIsNotFound() {
        put("ops", AZURERM_BODY, 201);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"enabled\":\"no\"}}")
            .when().patch(GROUP + "/ops" + API)
            .then().statusCode(400)
            .body("error.code", equalTo("BadRequest"));
        given().contentType(ContentType.JSON).body("{\"tags\":[]}")
            .when().patch(GROUP + "/ops" + API)
            .then().statusCode(400)
            .body("error.message", equalTo("The property 'tags' must be an object."));
        given().contentType(ContentType.JSON).body("{\"properties\":{\"enabled\":null}}")
            .when().patch(GROUP + "/ops" + API)
            .then().statusCode(400)
            .body("error.message", equalTo("The property 'enabled' must be true or false."));
        for (String nulled : new String[] {"tags", "properties"}) {
            given().contentType(ContentType.JSON).body("{\"" + nulled + "\":null}")
                .when().patch(GROUP + "/ops" + API)
                .then().statusCode(400)
                .body("error.message", equalTo("The property '" + nulled + "' must be an object."));
        }
        given().when().get(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.enabled", equalTo(true))
            .body("tags.env", equalTo("test"));

        given().contentType(ContentType.JSON).body("{\"properties\":{\"enabled\":false}}")
            .when().patch(GROUP + "/missing" + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void groupsAreListedByResourceGroupAndBySubscription() {
        put("ops", AZURERM_BODY, 201);
        put("min", MINIMAL_BODY, 201);
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(SUBSCRIPTION + "/resourceGroups/rg-other/providers/Microsoft.Insights/actionGroups/other" + API)
            .then().statusCode(201);

        given().when().get(GROUP + API)
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("ops", "min"))
            .body("value.type", everyItem(equalTo("Microsoft.Insights/ActionGroups")))
            .body("$", not(hasKey("nextLink")));
        given().when().get(SUBSCRIPTION + "/providers/Microsoft.Insights/actionGroups" + API)
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("ops", "min", "other"));
    }

    @Test
    void aDeleteRemovesTheGroupAndADeleteOfNothingAnswers204() {
        put("ops", AZURERM_BODY, 201);

        given().when().delete(GROUP + "/ops" + API).then().statusCode(200);
        given().when().get(GROUP + "/ops" + API).then().statusCode(404);
        given().when().delete(GROUP + "/ops" + API).then().statusCode(204);
        given().when().get(GROUP + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void aPutWithoutALocationIsRefused() {
        refused("{\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true}}", "LocationRequired",
            "The location property is required for this definition.");
        refused("{\"location\":\" \",\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true}}",
            "LocationRequired", "The location property is required for this definition.");
    }

    @Test
    void aMissingOrInvalidShortNameOrEnabledIsRefused() {
        refused("{\"location\":\"global\"}", "BadRequest", "The property 'groupShortName' is required.");
        refused("{\"location\":\"global\",\"properties\":{\"groupShortName\":7,\"enabled\":true}}", "BadRequest",
            "The property 'groupShortName' is required.");
        refused("{\"location\":\"global\",\"properties\":{\"groupShortName\":\"abcdefghijklm\",\"enabled\":true}}",
            "BadRequest", "The property 'groupShortName' must be at most 12 characters.");
        refused("{\"location\":\"global\",\"properties\":{\"groupShortName\":\"ops\"}}", "BadRequest",
            "The property 'enabled' is required and must be true or false.");
        refused("{\"location\":\"global\",\"properties\":{\"groupShortName\":\"ops\",\"enabled\":\"true\"}}",
            "BadRequest", "The property 'enabled' is required and must be true or false.");

        put("twelve", "{\"location\":\"global\",\"properties\":{\"groupShortName\":\"abcdefghijkl\","
            + "\"enabled\":false}}", 201);
    }

    @Test
    void malformedReceiversAreRefused() {
        String prefix = "{\"location\":\"global\",\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true,";
        refused(prefix + "\"emailReceivers\":{}}}", "BadRequest", "The property 'emailReceivers' must be an array.");
        refused(prefix + "\"smsReceivers\":[\"5555550100\"]}}", "BadRequest",
            "The property 'smsReceivers[0]' must be an object.");
        refused(prefix + "\"emailReceivers\":[{\"name\":\"a\",\"emailAddress\":\"a@example.com\"},{\"name\":\"b\"}]}}",
            "BadRequest", "The property 'emailReceivers[1].emailAddress' is required.");
        refused(prefix + "\"automationRunbookReceivers\":[{\"automationAccountId\":\"a\",\"runbookName\":\"r\","
            + "\"webhookResourceId\":\"w\"}]}}", "BadRequest",
            "The property 'automationRunbookReceivers[0].isGlobalRunbook' is required.");
        refused(prefix + "\"eventHubReceivers\":[{\"name\":\"e\",\"eventHubNameSpace\":\"ns\",\"eventHubName\":\"h\"}]}}",
            "BadRequest", "The property 'eventHubReceivers[0].subscriptionId' is required.");
        refused(prefix + "\"webhookReceivers\":null}}", "BadRequest", "The property 'webhookReceivers' must be an array.");
        given().when().get(GROUP + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void receiverMembersOfTheWrongTypeAreRefusedAndLeaveTheGroupAsItWas() {
        put("ops", AZURERM_BODY, 201);
        String prefix = "{\"location\":\"global\",\"properties\":{\"groupShortName\":\"ops\",\"enabled\":true,";
        String[][] cases = {
            {"\"emailReceivers\":[{\"name\":\"a\",\"emailAddress\":{\"to\":\"a@example.com\"}}]",
                "The property 'emailReceivers[0].emailAddress' must be a string."},
            {"\"smsReceivers\":[{\"name\":\"s\",\"countryCode\":1,\"phoneNumber\":\"5555550100\"}]",
                "The property 'smsReceivers[0].countryCode' must be a string."},
            {"\"webhookReceivers\":[{\"name\":\"h\",\"serviceUri\":\"https://example.com\",\"useAadAuth\":\"yes\"}]",
                "The property 'webhookReceivers[0].useAadAuth' must be true or false."},
            {"\"automationRunbookReceivers\":[{\"automationAccountId\":\"a\",\"runbookName\":\"r\","
                + "\"webhookResourceId\":\"w\",\"isGlobalRunbook\":\"false\"}]",
                "The property 'automationRunbookReceivers[0].isGlobalRunbook' must be true or false."},
            {"\"armRoleReceivers\":[{\"name\":\"o\",\"roleId\":\"r\",\"useCommonAlertSchema\":null}]",
                "The property 'armRoleReceivers[0].useCommonAlertSchema' must be true or false."},
        };
        for (String[] invalid : cases) {
            given().contentType(ContentType.JSON).body(prefix + invalid[0] + "}}")
                .when().put(GROUP + "/ops" + API)
                .then().statusCode(400)
                .body("error.code", equalTo("BadRequest"))
                .body("error.message", equalTo(invalid[1]));
        }
        given().when().get(GROUP + "/ops" + API)
            .then().statusCode(200)
            .body("properties.emailReceivers[0].emailAddress", equalTo("oncall@example.com"))
            .body("properties.smsReceivers[0].countryCode", equalTo("1"));
    }

    @Test
    void propertiesOrTagsThatAreNotObjectsAreRefused() {
        refused("{\"location\":\"global\",\"properties\":[]}", "BadRequest",
            "The property 'properties' must be an object.");
        refused("{\"location\":\"global\",\"tags\":\"env\",\"properties\":{\"groupShortName\":\"ops\","
            + "\"enabled\":true}}", "BadRequest", "The property 'tags' must be an object.");
        refused("{\"location\":\"global\",\"tags\":null,\"properties\":{\"groupShortName\":\"ops\","
            + "\"enabled\":true}}", "BadRequest", "The property 'tags' must be an object.");
    }

    @Test
    void notificationsAndReceiverSubscriptionsAreNotServed() {
        put("ops", AZURERM_BODY, 201);
        given().contentType(ContentType.JSON).body("{\"receiverName\":\"oncall\"}")
            .when().post(GROUP + "/ops/subscribe" + API).then().statusCode(404);
        given().contentType(ContentType.JSON).body("{\"alertType\":\"servicehealth\"}")
            .when().post(GROUP + "/ops/createNotifications" + API).then().statusCode(404);
        given().when().get(GROUP + "/ops/notificationStatus/1" + API).then().statusCode(404);
    }

    @Test
    void aGroupNamedThroughALowercaseNamespaceIsTheSameGroup() {
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(SUBSCRIPTION + "/resourceGroups/rg-ag/providers/microsoft.insights/actiongroups/min" + API)
            .then().statusCode(201);
        given().when().get(GROUP + "/min" + API)
            .then().statusCode(200)
            .body("properties.groupShortName", equalTo("min"));
        given().when().get(GROUP + API).then().statusCode(200).body("value.name", contains("min"));
    }
}
