package io.floci.az.services.eventhub;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * The {@code Microsoft.EventHub} management plane, at the api-version azurerm 4.x calls (2024-01-01), with Event Hubs
 * mocked so a namespace needs no Artemis broker. The bodies are the shapes {@code azurerm_eventhub_namespace} sends;
 * the answers pin what azurerm reads back.
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
@DisplayName("Microsoft.EventHub: namespaces, event hubs, consumer groups, authorization rules and the network rule set")
class EventHubArmServiceTest {

    private static final String SUB = "17900000-0000-4000-8000-000000000001";
    private static final String OTHER_SUB = "17900000-0000-4000-8000-000000000002";
    private static final String API = "?api-version=2024-01-01";
    private static final String KEY_PATTERN = "[A-Za-z0-9+/]{43}=";

    /** What azurerm sends for a Standard namespace with two throughput units. */
    private static final String NAMESPACE_BODY =
            "{\"location\": \"eastus\", \"sku\": {\"name\": \"Standard\", \"tier\": \"Standard\", \"capacity\": 2},"
                    + " \"properties\": {\"isAutoInflateEnabled\": false, \"disableLocalAuth\": false,"
                    + " \"publicNetworkAccess\": \"Enabled\", \"minimumTlsVersion\": \"1.2\"},"
                    + " \"tags\": {\"env\": \"test\"}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String namespaces(String sub, String rg) {
        return "/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/Microsoft.EventHub/namespaces";
    }

    private static String ns(String name) {
        return namespaces(SUB, "rg") + "/" + name;
    }

    private static Response put(String path, String body) {
        return given().contentType("application/json").body(body).when().put(path + API);
    }

    private static void createNamespace(String name) {
        put(ns(name), NAMESPACE_BODY).then().statusCode(201);
    }

    // ── Namespaces ───────────────────────────────────────────────────────────

    @Test
    void aNamespaceIsNotFoundUntilAPutCreatesItProvisioned() {
        given().get(ns("ehns-alpha") + API).then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));

        put(ns("ehns-alpha"), NAMESPACE_BODY).then().statusCode(201)
                .header("Azure-AsyncOperation", nullValue())
                .body("id", equalTo(ns("ehns-alpha")))
                .body("name", equalTo("ehns-alpha"))
                .body("type", equalTo("Microsoft.EventHub/Namespaces"))
                .body("location", equalTo("eastus"))
                .body("tags.env", equalTo("test"))
                .body("sku.name", equalTo("Standard"))
                .body("sku.tier", equalTo("Standard"))
                .body("sku.capacity", equalTo(2))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.status", equalTo("Active"))
                .body("properties.serviceBusEndpoint", equalTo("https://ehns-alpha.servicebus.windows.net:443/"))
                .body("properties.metricId", equalTo(SUB + ":ehns-alpha"))
                .body("properties.publicNetworkAccess", equalTo("Enabled"))
                .body("properties.disableLocalAuth", equalTo(false))
                .body("properties.isAutoInflateEnabled", equalTo(false));

        given().get(ns("ehns-alpha") + API).then().statusCode(200).body("sku.capacity", equalTo(2));
        put(ns("ehns-alpha"), NAMESPACE_BODY).then().statusCode(200);
    }

    @Test
    void maximumThroughputUnitsIsAlwaysAnsweredAsAzurermDereferencesIt() {
        createNamespace("ehns-mtu");
        given().get(ns("ehns-mtu") + API).then().statusCode(200).body("properties.maximumThroughputUnits", equalTo(0));

        put(ns("ehns-mtu"), NAMESPACE_BODY.replace("\"isAutoInflateEnabled\": false",
                "\"isAutoInflateEnabled\": true, \"maximumThroughputUnits\": 10")).then().statusCode(200)
                .body("properties.isAutoInflateEnabled", equalTo(true))
                .body("properties.maximumThroughputUnits", equalTo(10));
    }

    @Test
    void aNamespacePutStartsItsBrokerNamespaceAndADeleteStopsIt() {
        createNamespace("ehns-broker");
        given().get("/devstoreaccount1-eventhub/namespaces/ehns-broker").then().statusCode(200)
                .body("mocked", equalTo(true));

        given().delete(ns("ehns-broker") + API).then().statusCode(200);
        given().get("/devstoreaccount1-eventhub/namespaces/ehns-broker").then().statusCode(404);
    }

    @Test
    void anUnknownSkuIsRefused() {
        put(ns("ehns-badsku"), "{\"location\": \"eastus\", \"sku\": {\"name\": \"Gold\"}}").then()
                .statusCode(400).body("error.code", equalTo("BadRequest"));
        given().get(ns("ehns-badsku") + API).then().statusCode(404);
    }

    @Test
    void aNamespaceCannotMoveToAnotherLocation() {
        createNamespace("ehns-moved");
        put(ns("ehns-moved"), NAMESPACE_BODY.replace("eastus", "westus")).then().statusCode(400)
                .body("error.code", equalTo("InvalidResourceLocation"));
    }

    @Test
    void namespacesListByResourceGroupAndBySubscription() {
        createNamespace("ehns-list-one");
        put(namespaces(SUB, "rg2") + "/ehns-list-two", NAMESPACE_BODY).then().statusCode(201);

        given().get(namespaces(SUB, "rg") + API).then().statusCode(200)
                .body("value.name", equalTo(List.of("ehns-list-one")));
        given().get("/subscriptions/" + SUB + "/providers/Microsoft.EventHub/namespaces" + API).then()
                .statusCode(200).body("value.name", hasItems("ehns-list-one", "ehns-list-two"));
        given().contentType("application/json").body(NAMESPACE_BODY)
                .when().put(namespaces(SUB, "rg") + API).then().statusCode(405);
    }

    @Test
    void aNamespaceIsReadThroughAnotherCasingOfItsId() {
        createNamespace("Ehns-Casing");
        given().get("/subscriptions/" + SUB + "/resourcegroups/RG/providers/microsoft.eventhub/NAMESPACES/ehns-casing"
                + API).then().statusCode(200).body("name", equalTo("Ehns-Casing"));
    }

    @Test
    void patchingANamespaceMergesTagsAndProperties() {
        createNamespace("ehns-patch");
        given().contentType("application/json")
                .body("{\"tags\": {\"team\": \"core\"}, \"properties\": {\"publicNetworkAccess\": \"Disabled\"}}")
                .when().patch(ns("ehns-patch") + API).then().statusCode(200)
                .body("tags.team", equalTo("core"))
                .body("tags.env", nullValue())
                .body("properties.publicNetworkAccess", equalTo("Disabled"))
                .body("properties.minimumTlsVersion", equalTo("1.2"))
                .body("sku.capacity", equalTo(2));
    }

    @Test
    void patchingTheSkuKeepsWhatItDoesNotSend() {
        put(ns("ehns-sku"), NAMESPACE_BODY.replace("\"Standard\", \"tier\": \"Standard\"",
                "\"Premium\", \"tier\": \"Premium\"")).then().statusCode(201);

        given().contentType("application/json").body("{\"sku\": {\"capacity\": 4}}")
                .when().patch(ns("ehns-sku") + API).then().statusCode(200)
                .body("sku.name", equalTo("Premium"))
                .body("sku.capacity", equalTo(4));
        given().contentType("application/json").body("{\"sku\": {\"name\": \"Standard\"}}")
                .when().patch(ns("ehns-sku") + API).then().statusCode(200)
                .body("sku.name", equalTo("Standard"))
                .body("sku.tier", equalTo("Standard"))
                .body("sku.capacity", equalTo(4));
    }

    @Test
    void aSystemAssignedIdentityKeepsItsPrincipalAcrossWrites() {
        String body = NAMESPACE_BODY.replace("\"tags\"", "\"identity\": {\"type\": \"SystemAssigned\"}, \"tags\"");
        String principal = put(ns("ehns-identity"), body).then().statusCode(201)
                .body("identity.type", equalTo("SystemAssigned"))
                .body("identity.principalId", matchesPattern("[0-9a-f-]{36}"))
                .extract().path("identity.principalId");
        put(ns("ehns-identity"), body).then().statusCode(200).body("identity.principalId", equalTo(principal));
        put(ns("ehns-identity"), NAMESPACE_BODY).then().statusCode(200).body("identity", nullValue());
        String misspelt = NAMESPACE_BODY.replace("\"tags\"", "\"identity\": {\"type\": \"SystemAsigned\"}, \"tags\"");
        put(ns("ehns-identity"), misspelt).then().statusCode(400);
    }

    @Test
    void deletingANamespaceRemovesItWithItsRulesAndNetworkRuleSet() {
        createNamespace("ehns-delete");
        put(ns("ehns-delete") + "/authorizationRules/sender", "{\"properties\": {\"rights\": [\"Send\"]}}").then()
                .statusCode(200);

        given().delete(ns("ehns-delete") + API).then().statusCode(200);
        given().get(ns("ehns-delete") + API).then().statusCode(404);
        given().delete(ns("ehns-delete") + API).then().statusCode(204);

        createNamespace("ehns-delete");
        given().get(ns("ehns-delete") + "/authorizationRules" + API).then().statusCode(200)
                .body("value.name", equalTo(List.of("RootManageSharedAccessKey")));
    }

    @Test
    void aNameAnEventHubsOrServiceBusNamespaceHoldsIsTakenForBoth() {
        createNamespace("shared-global");
        put(namespaces(OTHER_SUB, "rg") + "/shared-global", NAMESPACE_BODY).then().statusCode(409);
        put("/subscriptions/" + OTHER_SUB + "/resourceGroups/rg/providers/Microsoft.ServiceBus/namespaces/shared-global",
                "{\"location\": \"eastus\", \"sku\": {\"name\": \"Standard\"}}").then().statusCode(409);

        given().contentType("application/json").body("{\"name\": \"shared-global\"}")
                .when().post("/subscriptions/" + OTHER_SUB + "/providers/Microsoft.EventHub/checkNameAvailability"
                        + API)
                .then().statusCode(200).body("nameAvailable", equalTo(false)).body("reason", equalTo("NameInUse"));
        given().contentType("application/json").body("{\"name\": \"ab\"}")
                .when().post("/subscriptions/" + OTHER_SUB + "/providers/Microsoft.EventHub/checkNameAvailability"
                        + API)
                .then().statusCode(200).body("nameAvailable", equalTo(false)).body("reason", equalTo("InvalidName"));
    }

    // ── Network rule set ─────────────────────────────────────────────────────

    @Test
    void theNetworkRuleSetAnswersAzuresDefaultsUntilAPutStoresOne() {
        createNamespace("ehns-network");
        given().get(ns("ehns-network") + "/networkRuleSets/default" + API).then().statusCode(200)
                .body("name", equalTo("default"))
                .body("type", equalTo("Microsoft.EventHub/Namespaces/NetworkRuleSets"))
                .body("properties.defaultAction", equalTo("Allow"))
                .body("properties.publicNetworkAccess", equalTo("Enabled"))
                .body("properties.trustedServiceAccessEnabled", equalTo(false))
                .body("properties.ipRules", equalTo(List.of()));

        put(ns("ehns-network") + "/networkRuleSets/default", "{\"properties\": {\"defaultAction\": \"Deny\","
                + " \"publicNetworkAccess\": \"Disabled\", \"trustedServiceAccessEnabled\": true,"
                + " \"virtualNetworkRules\": [], \"ipRules\": []}}").then().statusCode(200)
                .body("properties.defaultAction", equalTo("Deny"));
        given().get(ns("ehns-network") + "/networkRuleSets" + API).then().statusCode(200)
                .body("value[0].properties.defaultAction", equalTo("Deny"))
                .body("value[0].properties.trustedServiceAccessEnabled", equalTo(true));

        given().get(ns("ehns-network") + "/networkRuleSets/other" + API).then().statusCode(404);
        given().get(ns("ehns-missing") + "/networkRuleSets/default" + API).then().statusCode(404)
                .body("error.code", equalTo("ParentResourceNotFound"));
    }

    // ── Authorization rules ──────────────────────────────────────────────────

    @Test
    void theRootRuleIsCreatedWithTheNamespaceAndListsItsKeys() {
        createNamespace("ehns-root");
        given().get(ns("ehns-root") + "/authorizationRules/RootManageSharedAccessKey" + API).then().statusCode(200)
                .body("properties.rights", equalTo(List.of("Listen", "Send", "Manage")));

        given().post(ns("ehns-root") + "/authorizationRules/RootManageSharedAccessKey/listKeys" + API).then()
                .statusCode(200)
                .body("keyName", equalTo("RootManageSharedAccessKey"))
                .body("primaryKey", matchesPattern(KEY_PATTERN))
                .body("secondaryKey", matchesPattern(KEY_PATTERN))
                .body("primaryConnectionString", startsWith("Endpoint=sb://"))
                .body("primaryConnectionString", matchesPattern(
                        ".*;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=" + KEY_PATTERN
                                + ";UseDevelopmentEmulator=true"));
    }

    @Test
    void aRuleIsCreatedReadListedRegeneratedAndDeleted() {
        createNamespace("ehns-rules");
        String rule = ns("ehns-rules") + "/authorizationRules/listener";
        put(rule, "{\"properties\": {\"rights\": [\"listen\"]}}").then().statusCode(200)
                .body("properties.rights", equalTo(List.of("Listen")));
        given().get(ns("ehns-rules") + "/authorizationRules" + API).then().statusCode(200)
                .body("value.name", hasItems("RootManageSharedAccessKey", "listener"));

        String before = given().post(rule + "/listKeys" + API).then().statusCode(200).extract().path("primaryKey");
        given().contentType("application/json").body("{\"keyType\": \"PrimaryKey\"}")
                .when().post(rule + "/regenerateKeys" + API).then().statusCode(200)
                .body("primaryKey", not(equalTo(before)));

        put(rule, "{\"properties\": {\"rights\": [\"Manage\"]}}").then().statusCode(400);
        given().delete(rule + API).then().statusCode(200);
        given().get(rule + API).then().statusCode(404);
        given().delete(rule + API).then().statusCode(204);
    }

    // ── Event hubs ───────────────────────────────────────────────────────────

    private static void createNamespace(String name, String tier) {
        put(ns(name), NAMESPACE_BODY.replace("\"Standard\"", "\"" + tier + "\"")).then().statusCode(201);
    }

    private static String hub(String namespace, String name) {
        return ns(namespace) + "/eventhubs/" + name;
    }

    private static Response putHub(String namespace, String name, String properties) {
        return put(hub(namespace, name), "{\"properties\": {" + properties + "}}");
    }

    @Test
    void anEventHubPutWithoutPropertiesGetsAzuresDefaults() {
        createNamespace("ehns-default");
        given().get(hub("ehns-default", "hub") + API).then().statusCode(404)
                .body("error.code", equalTo("ResourceNotFound"));

        put(hub("ehns-default", "hub"), "{}").then().statusCode(200)
                .body("id", equalTo(hub("ehns-default", "hub")))
                .body("name", equalTo("hub"))
                .body("type", equalTo("Microsoft.EventHub/namespaces/eventhubs"))
                .body("location", equalTo("eastus"))
                .body("properties.partitionCount", equalTo(4))
                .body("properties.partitionIds", equalTo(List.of("0", "1", "2", "3")))
                .body("properties.messageRetentionInDays", equalTo(7))
                .body("properties.retentionDescription.cleanupPolicy", equalTo("Delete"))
                .body("properties.retentionDescription.retentionTimeInHours", equalTo(168))
                .body("properties.status", equalTo("Active"))
                .body("properties.createdAt", matchesPattern("\\d{4}-.*Z"))
                .body("properties.captureDescription", nullValue());
        given().get(hub("ehns-default", "HUB") + API).then().statusCode(200).body("name", equalTo("hub"));
    }

    @Test
    void eventHubsAreListedAndDeletedWithWhatIsUnderThem() {
        createNamespace("ehns-hublist");
        putHub("ehns-hublist", "one", "\"partitionCount\": 1").then().statusCode(200);
        putHub("ehns-hublist", "two", "\"partitionCount\": 2").then().statusCode(200);
        put(hub("ehns-hublist", "one") + "/consumergroups/mine", "{}").then().statusCode(200);
        put(hub("ehns-hublist", "one") + "/authorizationRules/send", "{\"properties\": {\"rights\": [\"Send\"]}}")
                .then().statusCode(200);
        given().get(ns("ehns-hublist") + "/eventhubs" + API).then().statusCode(200)
                .body("value.name", equalTo(List.of("one", "two")));

        given().delete(hub("ehns-hublist", "one") + API).then().statusCode(200);
        given().delete(hub("ehns-hublist", "one") + API).then().statusCode(204);
        given().get(hub("ehns-hublist", "one") + "/consumergroups" + API).then().statusCode(404)
                .body("error.code", equalTo("ParentResourceNotFound"));
        putHub("ehns-hublist", "one", "").then().statusCode(200);
        given().get(hub("ehns-hublist", "one") + "/consumergroups" + API).then().statusCode(200)
                .body("value.name", equalTo(List.of("$Default")));
        given().get(hub("ehns-hublist", "one") + "/authorizationRules" + API).then().statusCode(200)
                .body("value", equalTo(List.of()));

        given().delete(ns("ehns-hublist") + API).then().statusCode(200);
        createNamespace("ehns-hublist");
        given().get(ns("ehns-hublist") + "/eventhubs" + API).then().statusCode(200).body("value", equalTo(List.of()));
    }

    @Test
    void anEventHubOfAMissingNamespaceHasNoParent() {
        put(hub("ehns-missing", "hub"), "{}").then().statusCode(404)
                .body("error.code", equalTo("ParentResourceNotFound"));
    }

    @Test
    void theRetentionIsAnsweredInHoursAndInDaysRoundedUp() {
        createNamespace("ehns-hours");
        putHub("ehns-hours", "days", "\"messageRetentionInDays\": 2").then().statusCode(200)
                .body("properties.retentionDescription.retentionTimeInHours", equalTo(48))
                .body("properties.messageRetentionInDays", equalTo(2));
        putHub("ehns-hours", "hours",
                "\"retentionDescription\": {\"cleanupPolicy\": \"Delete\", \"retentionTimeInHours\": 7}").then()
                .statusCode(200)
                .body("properties.retentionDescription.retentionTimeInHours", equalTo(7))
                .body("properties.messageRetentionInDays", equalTo(1));

        // azurerm sends the days it read back on every update; they must not widen the seven hours to a day.
        putHub("ehns-hours", "hours", "\"messageRetentionInDays\": 1, \"status\": \"Active\"").then().statusCode(200)
                .body("properties.retentionDescription.retentionTimeInHours", equalTo(7));
        putHub("ehns-hours", "hours", "\"messageRetentionInDays\": 3").then().statusCode(200)
                .body("properties.retentionDescription.retentionTimeInHours", equalTo(72));
    }

    @Test
    void aCompactedHubAnswersNoRetentionHoursAndTheLongestDays() {
        createNamespace("ehns-compact");
        String compact = "\"retentionDescription\": {\"cleanupPolicy\": \"Compact\","
                + " \"tombstoneRetentionTimeInHours\": 24}";
        putHub("ehns-compact", "hub", compact).then().statusCode(200)
                .body("properties.retentionDescription.cleanupPolicy", equalTo("Compact"))
                .body("properties.retentionDescription.tombstoneRetentionTimeInHours", equalTo(24))
                .body("properties.retentionDescription.retentionTimeInHours", nullValue())
                .body("properties.messageRetentionInDays", equalTo(Long.MAX_VALUE));
        putHub("ehns-compact", "hub", "\"messageRetentionInDays\": 0").then().statusCode(200)
                .body("properties.retentionDescription.cleanupPolicy", equalTo("Compact"))
                .body("properties.retentionDescription.tombstoneRetentionTimeInHours", equalTo(24));
    }

    @Test
    void theTierBoundsPartitionsRetentionAndConsumerGroups() {
        createNamespace("ehns-basic", "Basic");
        createNamespace("ehns-standard", "Standard");
        createNamespace("ehns-premium", "Premium");

        putHub("ehns-basic", "hub", "").then().statusCode(200).body("properties.messageRetentionInDays", equalTo(1));
        putHub("ehns-basic", "long", "\"messageRetentionInDays\": 2").then().statusCode(400);
        put(hub("ehns-basic", "hub") + "/consumergroups/more", "{}").then().statusCode(400);

        putHub("ehns-standard", "none", "\"partitionCount\": 0").then().statusCode(400);
        putHub("ehns-standard", "wide", "\"partitionCount\": 32").then().statusCode(200);
        putHub("ehns-standard", "wider", "\"partitionCount\": 33").then().statusCode(400)
                .body("error.code", equalTo("BadRequest"));
        putHub("ehns-standard", "long", "\"messageRetentionInDays\": 7").then().statusCode(200);
        putHub("ehns-standard", "longer", "\"messageRetentionInDays\": 8").then().statusCode(400);
        given().get(hub("ehns-standard", "wider") + API).then().statusCode(404);

        putHub("ehns-premium", "hub", "\"partitionCount\": 100, \"messageRetentionInDays\": 90").then()
                .statusCode(200);
        putHub("ehns-premium", "more", "\"partitionCount\": 101").then().statusCode(400);
    }

    @Test
    void onlyAPremiumHubChangesItsPartitionCountAndOnlyUpwards() {
        createNamespace("ehns-grow-std", "Standard");
        putHub("ehns-grow-std", "hub", "\"partitionCount\": 2").then().statusCode(200);
        putHub("ehns-grow-std", "hub", "\"partitionCount\": 3").then().statusCode(400);
        putHub("ehns-grow-std", "hub", "\"partitionCount\": 2").then().statusCode(200);

        createNamespace("ehns-grow-prem", "Premium");
        putHub("ehns-grow-prem", "hub", "\"partitionCount\": 2").then().statusCode(200);
        putHub("ehns-grow-prem", "hub", "\"partitionCount\": 3").then().statusCode(200)
                .body("properties.partitionIds", equalTo(List.of("0", "1", "2")));
        putHub("ehns-grow-prem", "hub", "\"partitionCount\": 1").then().statusCode(400);
        putHub("ehns-grow-prem", "hub", "").then().statusCode(200).body("properties.partitionCount", equalTo(3));
    }

    @Test
    void statusMetadataAndCaptureAreAnsweredAsSent() {
        createNamespace("ehns-capture");
        putHub("ehns-capture", "hub", "\"status\": \"SendDisabled\", \"userMetadata\": \"note\","
                + " \"captureDescription\": {\"enabled\": true, \"encoding\": \"Avro\", \"intervalInSeconds\": 120}")
                .then().statusCode(200)
                .body("properties.status", equalTo("SendDisabled"))
                .body("properties.userMetadata", equalTo("note"))
                .body("properties.captureDescription.intervalInSeconds", equalTo(120));
        putHub("ehns-capture", "hub", "\"status\": \"Creating\"").then().statusCode(400);
        putHub("ehns-capture", "hub", "\"partitionCount\": \"two\"").then().statusCode(400);
    }

    @Test
    void namesTheBrokerCannotTakeAreRefusedInEveryMode() {
        createNamespace("ehns-names");
        putHub("ehns-names", "a,b", "").then().statusCode(400).body("error.code", equalTo("InvalidResourceName"));
        putHub("ehns-names", "-hub", "").then().statusCode(400);
        putHub("ehns-names", "h.u_b-1", "").then().statusCode(200);
        put(hub("ehns-names", "h.u_b-1") + "/consumergroups/g=1", "{}").then().statusCode(400);
        put(hub("ehns-names", "h.u_b-1") + "/consumergroups/" + "g".repeat(51), "{}").then().statusCode(400);
    }

    // ── Consumer groups ──────────────────────────────────────────────────────

    @Test
    void aConsumerGroupIsCreatedReadListedUpdatedAndDeleted() {
        createNamespace("ehns-groups");
        putHub("ehns-groups", "hub", "").then().statusCode(200);
        String groups = hub("ehns-groups", "hub") + "/consumergroups";
        given().get(groups + "/$Default" + API).then().statusCode(200).body("name", equalTo("$Default"));

        put(groups + "/app", "{\"properties\": {\"userMetadata\": \"one\"}}").then().statusCode(200)
                .body("id", equalTo(groups + "/app"))
                .body("type", equalTo("Microsoft.EventHub/namespaces/eventhubs/consumergroups"))
                .body("location", equalTo("eastus"))
                .body("properties.userMetadata", equalTo("one"))
                .body("properties.createdAt", matchesPattern("\\d{4}-.*Z"));
        put(groups + "/app", "{\"properties\": {}}").then().statusCode(200)
                .body("properties.userMetadata", nullValue());
        given().get(groups + API).then().statusCode(200).body("value.name", equalTo(List.of("$Default", "app")));

        given().delete(groups + "/app" + API).then().statusCode(200);
        given().delete(groups + "/app" + API).then().statusCode(204);
        given().get(groups + "/app" + API).then().statusCode(404);
        given().delete(groups + "/$Default" + API).then().statusCode(400);
    }

    @Test
    void aStandardHubHasAtMostTwentyConsumerGroups() {
        createNamespace("ehns-twenty");
        putHub("ehns-twenty", "hub", "").then().statusCode(200);
        for (int i = 1; i < 20; i++) {
            put(hub("ehns-twenty", "hub") + "/consumergroups/g" + i, "{}").then().statusCode(200);
        }
        put(hub("ehns-twenty", "hub") + "/consumergroups/g20", "{}").then().statusCode(400);
        put(hub("ehns-twenty", "hub") + "/consumergroups/g19", "{}").then().statusCode(200);
    }

    // ── Event hub authorization rules ────────────────────────────────────────

    @Test
    void anEventHubRulesConnectionStringNamesTheHub() {
        createNamespace("ehns-hubrule");
        putHub("ehns-hubrule", "hub", "").then().statusCode(200);
        String rule = hub("ehns-hubrule", "hub") + "/authorizationRules/sender";
        put(rule, "{\"properties\": {\"rights\": [\"Send\"]}}").then().statusCode(200)
                .body("id", equalTo(rule))
                .body("type", equalTo("Microsoft.EventHub/namespaces/eventhubs/authorizationrules"));
        String key = given().post(rule + "/listKeys" + API).then().statusCode(200)
                .body("keyName", equalTo("sender"))
                .body("primaryConnectionString", matchesPattern(
                        "Endpoint=sb://.*;SharedAccessKeyName=sender;SharedAccessKey=" + KEY_PATTERN
                                + ";UseDevelopmentEmulator=true;EntityPath=hub"))
                .extract().path("primaryKey");
        given().contentType("application/json").body("{\"keyType\": \"PrimaryKey\"}")
                .when().post(rule + "/regenerateKeys" + API).then().statusCode(200)
                .body("primaryKey", not(equalTo(key)));

        given().get(ns("ehns-hubrule") + "/authorizationRules" + API).then().statusCode(200)
                .body("value.name", equalTo(List.of("RootManageSharedAccessKey")));
        given().delete(rule + API).then().statusCode(200);
        given().get(rule + API).then().statusCode(404);
    }

    @Test
    void onlyARuleHasKeyActions() {
        createNamespace("ehns-actions");
        putHub("ehns-actions", "hub", "").then().statusCode(200);
        String hub = hub("ehns-actions", "hub");
        String group = hub + "/consumergroups/app";
        put(group, "{}").then().statusCode(200);
        for (String resource : List.of(hub, group, ns("ehns-actions") + "/networkRuleSets/default")) {
            for (String action : List.of("/listKeys", "/regenerateKeys")) {
                given().delete(resource + action + API).then().statusCode(404);
                put(resource + action, "{}").then().statusCode(404);
                given().post(resource + action + API).then().statusCode(404);
            }
            given().get(resource + API).then().statusCode(200);
        }
        // The names are free for a hub, a consumer group and a rule.
        putHub("ehns-actions", "listKeys", "").then().statusCode(200).body("name", equalTo("listKeys"));
        for (String name : List.of("listKeys", "regenerateKeys")) {
            put(hub + "/consumergroups/" + name, "{}").then().statusCode(200).body("name", equalTo(name));
            given().get(hub + "/consumergroups/" + name + API).then().statusCode(200).body("name", equalTo(name));
        }
        // Also where the hub has the name of the type the actions belong to.
        String odd = hub("ehns-actions", "authorizationRules");
        putHub("ehns-actions", "authorizationRules", "").then().statusCode(200);
        put(odd + "/consumergroups/listKeys", "{}").then().statusCode(200).body("name", equalTo("listKeys"));
        put(hub + "/authorizationRules/listKeys", "{\"properties\": {\"rights\": [\"Send\"]}}").then()
                .statusCode(200);
        given().post(hub + "/authorizationRules/listKeys/listKeys" + API).then().statusCode(200)
                .body("keyName", equalTo("listKeys"));
    }

    @Test
    void otherChildTypesAreStillNotServed() {
        createNamespace("ehns-other");
        given().get(ns("ehns-other") + "/schemagroups/group" + API).then().statusCode(404);
    }
}
