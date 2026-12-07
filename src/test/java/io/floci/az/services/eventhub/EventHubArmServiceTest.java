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
@DisplayName("Microsoft.EventHub: namespaces, authorization rules and the network rule set")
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

    @Test
    void eventHubsUnderANamespaceAreNotServedYet() {
        createNamespace("ehns-hubs");
        put(ns("ehns-hubs") + "/eventhubs/hub", "{\"properties\": {\"partitionCount\": 2}}").then().statusCode(404);
    }
}
