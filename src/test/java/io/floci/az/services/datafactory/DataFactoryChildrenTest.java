package io.floci.az.services.datafactory;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Integration runtimes and managed virtual networks. As in {@link DataFactoryArmServiceTest}, the expected answers are
 * recorded from Azure unless a test says otherwise.
 */
@QuarkusTest
@DisplayName("Microsoft.DataFactory: integration runtimes and managed virtual networks")
class DataFactoryChildrenTest {

    private static final String API = "?api-version=2018-06-01";
    private static final String FACTORY = "/subscriptions/df000000-0000-4000-8000-000000000003/resourceGroups/rg"
            + "/providers/Microsoft.DataFactory/factories/Adf-One";
    private static final String MISSING_FACTORY = FACTORY + "-none";
    private static final String NETWORK = FACTORY + "/managedVirtualNetworks/default";
    private static final String SELF_HOSTED = "{\"name\": \"ir1\", \"properties\": {\"type\": \"SelfHosted\", "
            + "\"description\": \"\", \"typeProperties\": {\"selfContainedInteractiveAuthoringEnabled\": false}}}";
    private static final String MANAGED = """
            {"properties": {"type": "Managed", "typeProperties": {"computeProperties": {"location": "AutoResolve",
             "dataFlowProperties": {"computeType": "General", "coreCount": 8, "timeToLive": 0, "cleanup": true}}}}}""";
    private static final String KEY = "IR@([0-9a-f-]{36})@Adf-One@ServiceEndpoint=adf-one\\.eastus2\\.datafactory"
            + "\\.azure\\.net@[A-Za-z0-9+/]{43}=";

    @BeforeEach
    void createFactory() {
        given().post("/_floci/state/reset").then().statusCode(200);
        json("{\"location\": \"eastus2\"}").when().put(FACTORY + API).then().statusCode(200);
    }

    private static RequestSpecification json(String body) {
        return given().contentType("application/json").body(body);
    }

    private static String runtime(String name) {
        return FACTORY + "/integrationRuntimes/" + name;
    }

    private static Response putRuntime(String name, String body) {
        return json(body).when().put(runtime(name) + API);
    }

    private static Response action(String name, String action) {
        return given().when().post(runtime(name) + "/" + action + API);
    }

    @Test
    void aRuntimeIsAnsweredAsSentUnderItsLowercaseType() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200)
            .body("keySet()", contains("id", "name", "type", "properties", "etag"))
            .body("id", equalTo(FACTORY + "/integrationruntimes/ir1"))
            .body("name", equalTo("ir1"))
            .body("type", equalTo("Microsoft.DataFactory/factories/integrationruntimes"))
            .body("properties", equalTo(Map.of("type", "SelfHosted", "description", "",
                "typeProperties", Map.of("selfContainedInteractiveAuthoringEnabled", false))))
            .body("etag", matchesPattern("[0-9a-f]{8}-0000-0200-0000-[0-9a-f]{12}"));
        putRuntime("az1", MANAGED).then().statusCode(200)
            .body("properties.typeProperties.computeProperties.location", equalTo("AutoResolve"))
            .body("properties.typeProperties.computeProperties.dataFlowProperties.coreCount", equalTo(8));

        given().when().get(FACTORY + "/integrationRuntimes" + API).then().statusCode(200)
            .body("value.name.sort()", contains("az1", "ir1"));
    }

    @Test
    void aReadInAnotherCasingAnswersTheNameItAskedFor() {
        String etag = putRuntime("ir1", SELF_HOSTED).path("etag");
        given().when().get(runtime("IR1") + API).then().statusCode(200)
            .body("id", equalTo(FACTORY + "/integrationruntimes/IR1"))
            .body("name", equalTo("IR1"))
            .body("etag", equalTo(etag));
        given().when().get(FACTORY + "/integrationRuntimes" + API).then().body("value.name", contains("ir1"));
    }

    @Test
    void anUpdateReplacesThePropertiesAndKeepsTheKeys() {
        String etag = putRuntime("ir1", SELF_HOSTED).path("etag");
        Map<String, String> keys = action("ir1", "listAuthKeys").path("$");

        putRuntime("ir1", "{\"properties\": {\"type\": \"SelfHosted\", \"description\": \"d\"}}")
            .then().statusCode(200)
            .body("properties", equalTo(Map.of("type", "SelfHosted", "description", "d")))
            .body("etag", not(equalTo(etag)));

        assertEquals(keys, action("ir1", "listAuthKeys").path("$"));
    }

    @Test
    void computeSettingsAreNotChecked() {
        putRuntime("az1", "{\"properties\": {\"type\": \"Managed\"}}").then().statusCode(200);
        putRuntime("az2", "{\"properties\": {\"type\": \"Managed\", \"typeProperties\": {\"computeProperties\": "
            + "{\"location\": \"nowhere\", \"dataFlowProperties\": {\"computeType\": \"Bogus\", \"coreCount\": 7}}}}}")
            .then().statusCode(200)
            .body("properties.typeProperties.computeProperties.dataFlowProperties.coreCount", equalTo(7));
    }

    @Test
    void aRuntimeThatDoesNotExistNamesItselfAsTheTarget() {
        given().when().get(runtime("AutoResolveIntegrationRuntime") + API).then().statusCode(404)
            .body("error.code", equalTo("NotFound"))
            .body("error.message", equalTo("The document could not be retrieved because it does not exist."))
            .body("error.target", equalTo(FACTORY + "/integrationruntimes/AutoResolveIntegrationRuntime"))
            .body("error", hasKey("details"))
            .body("error.details", nullValue());
        json("{}").when().patch(runtime("ir1") + API).then().statusCode(404);
        for (String action : List.of("getStatus", "listAuthKeys", "regenerateAuthKey")) {
            action("ir1", action).then().statusCode(404).body("error.code", equalTo("NotFound"));
        }
        given().when().delete(runtime("ir1") + API).then().statusCode(204);
    }

    @Test
    void deletingARuntimeAnswers200Once() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        given().when().delete(runtime("IR1") + API).then().statusCode(200).body(emptyString());
        given().when().delete(runtime("ir1") + API).then().statusCode(204);
        given().when().get(runtime("ir1") + API).then().statusCode(404);
    }

    @Test
    void aRuntimeNeedsItsFactory() {
        String path = MISSING_FACTORY + "/integrationRuntimes/ir1" + API;
        String message = "' on resource(s) of type 'factories/integrationRuntimes', because the parent resource '"
            + MISSING_FACTORY + "' could not be found.";
        json(SELF_HOSTED).when().put(path).then().statusCode(404)
            .body("error.code", equalTo("ParentResourceNotFound"))
            .body("error.message", equalTo("Failed to perform 'write" + message));
        given().when().get(path).then().statusCode(404)
            .body("error.message", equalTo("Failed to perform 'read" + message));
        given().when().get(MISSING_FACTORY + "/integrationRuntimes" + API).then().statusCode(404)
            .body("error.code", equalTo("ParentResourceNotFound"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"properties\": {}}", "{\"properties\": {\"type\": \"Bogus\"}}"})
    void aTypeAzureDoesNotKnowIsRefused(String body) {
        putRuntime("ir1", body).then().statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", equalTo("Parameter type is not valid."))
            .body("error", hasKey("target"));
    }

    @Test
    void otherMalformedRuntimesAreRefused() {
        putRuntime("ir1", "{}").then().statusCode(400)
            .body("error.code", equalTo("MissingRequiredProperty"))
            .body("error.message", equalTo("Missing required property 'properties' on entity"));
        putRuntime("bad_name", SELF_HOSTED).then().statusCode(400).body("error.code", equalTo("InvalidName"));
        putRuntime("ir1", "{\"properties\"").then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));
        given().when().get(FACTORY + "/integrationRuntimes" + API).then().body("value", empty());
    }

    @Test
    void theTypeOfARuntimeIsFixed() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        putRuntime("ir1", MANAGED).then().statusCode(409)
            .body("error.code", equalTo("DataFactoryPropertyUpdateNotSupported"))
            .body("error.message", equalTo("Updating property type is not supported."));
        given().when().get(runtime("ir1") + API).then().body("properties.type", equalTo("SelfHosted"));
    }

    @Test
    void aRuntimeIgnoresIfMatch() {
        String etag = putRuntime("ir1", SELF_HOSTED).path("etag");
        json(SELF_HOSTED).header("If-Match", "\"stale\"").when().put(runtime("ir1") + API).then().statusCode(200)
            .body("etag", not(equalTo(etag)));
        json(SELF_HOSTED).header("If-Match", "\"stale\"").when().put(runtime("ir2") + API).then().statusCode(200);
        json("{\"autoUpdate\": \"Off\"}").header("If-Match", "\"stale\"").when().patch(runtime("ir1") + API)
            .then().statusCode(200);
    }

    @Test
    void aStaleIfMatchLeavesTheManagedNetworkAlone() {
        String etag = json("{\"properties\": {}}").when().put(NETWORK + API).path("etag");
        json("{\"properties\": {}}").header("If-Match", "\"stale\"").when().put(NETWORK + API).then().statusCode(412)
            .body("error.code", equalTo("PreconditionFailed"))
            .body("error.message", equalTo("The document 'default' could not be updated because of etag conflict."))
            .body("error.target", endsWith("/managedvirtualnetworks/default"));
        given().when().get(NETWORK + API).then().statusCode(200).body("etag", equalTo(etag));
        json("{\"properties\": {}}").header("If-Match", etag).when().put(NETWORK + API).then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"properties\": null}", "{\"properties\": \"x\"}", "{\"properties\": []}"})
    void aManagedNetworkNeedsAPropertiesObject(String body) {
        json(body).when().put(NETWORK + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidResourceRequest"))
            .body("error.message", equalTo("Invalid resource request. Resource type: 'ManagedVirtualNetwork', "
                + "Resource name: 'default' 'Error: Invalid payload'."));
        given().when().get(NETWORK + API).then().statusCode(404);
        json(body).when().put(FACTORY + "/managedVirtualNetworks/other" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidMVNetName"));
    }

    @Test
    void bothAuthKeysCarryTheFactoryAndItsHost() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        Response keys = action("ir1", "listAuthKeys");

        keys.then().statusCode(200)
            .body("keySet()", contains("authKey1", "authKey2"))
            .body("authKey1", matchesPattern(KEY))
            .body("authKey2", matchesPattern(KEY));
        String first = keys.path("authKey1");
        String second = keys.path("authKey2");
        assertNotEquals(first, second);
        assertEquals(first.split("@")[1], second.split("@")[1]);
        assertEquals(first, action("ir1", "listAuthKeys").path("authKey1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"authKey1", "authKey2"})
    void regeneratingAKeyAnswersThatKeyAndKeepsTheOther(String keyName) {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        Map<String, String> before = action("ir1", "listAuthKeys").path("$");
        String other = "authKey1".equals(keyName) ? "authKey2" : "authKey1";

        Response regenerated = json("{\"keyName\": \"" + keyName + "\"}").when()
            .post(runtime("ir1") + "/regenerateAuthKey" + API);

        regenerated.then().statusCode(200).body("keySet()", contains(keyName)).body(keyName, matchesPattern(KEY));
        Map<String, String> after = action("ir1", "listAuthKeys").path("$");
        assertEquals(regenerated.path(keyName), after.get(keyName));
        assertNotEquals(before.get(keyName), after.get(keyName));
        assertEquals(before.get(other), after.get(other));
    }

    @Test
    void anUnknownKeyNameIsRefused() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        json("{\"keyName\": \"bogus\"}").when().post(runtime("ir1") + "/regenerateAuthKey" + API)
            .then().statusCode(400)
            .body("error.code", equalTo("ArgumentInvalid"))
            .body("error.message", equalTo("Argument RegenerateAuthKeyParameters has an invalid value bogus."))
            .body("error.target", equalTo(FACTORY + "/integrationruntimes/ir1"));
    }

    @Test
    void aManagedRuntimeHasNoKeys() {
        putRuntime("az1", MANAGED).then().statusCode(200);
        action("az1", "listAuthKeys").then().statusCode(405).body(emptyString());
        action("az1", "regenerateAuthKey").then().statusCode(405);
    }

    @Test
    void aSelfHostedRuntimeWaitsForANode() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        action("ir1", "getStatus").then().statusCode(200)
            .body("name", equalTo("ir1"))
            .body("properties.dataFactoryName", equalTo("Adf-One"))
            .body("properties.state", equalTo("NeedRegistration"))
            .body("properties.type", equalTo("SelfHosted"))
            .body("properties.typeProperties.keySet()", contains("serviceRegion", "autoUpdate",
                "internalChannelEncryption", "taskQueueId", "nodes", "serviceUrls", "links", "versionStatus",
                "capabilities", "latestVersion", "newerVersions", "selfContainedInteractiveAuthoringEnabled",
                "createTime"))
            .body("properties.typeProperties.autoUpdate", equalTo("On"))
            .body("properties.typeProperties.internalChannelEncryption", equalTo("NotSet"))
            .body("properties.typeProperties.nodes", empty())
            .body("properties.typeProperties.links", empty())
            .body("properties.typeProperties.versionStatus", equalTo("None"))
            .body("properties.typeProperties.capabilities", equalTo(Map.of()))
            .body("properties.typeProperties.newerVersions", hasSize(5))
            .body("properties.typeProperties.selfContainedInteractiveAuthoringEnabled", equalTo(false))
            .body("properties.typeProperties.serviceUrls", contains("adf-one.eastus2.datafactory.azure.net"));
    }

    @Test
    void theStatusFollowsTheInteractiveAuthoringSetting() {
        putRuntime("ir1", SELF_HOSTED.replace("false", "true")).then().statusCode(200);
        action("ir1", "getStatus").then().statusCode(200)
            .body("properties.typeProperties.selfContainedInteractiveAuthoringEnabled", equalTo(true));
    }

    @Test
    void aManagedRuntimeIsOnline() {
        putRuntime("az1", MANAGED).then().statusCode(200);
        action("az1", "getStatus").then().statusCode(200)
            .body("$", equalTo(Map.of("properties", Map.of("state", "Online", "type", "Managed"))));
    }

    @Test
    void aPatchSetsTheUpdateScheduleAndLeavesTheResourceAsItIs() {
        String etag = putRuntime("ir1", SELF_HOSTED).path("etag");
        json("{\"autoUpdate\": \"Off\", \"updateDelayOffset\": \"\\\"PT3H\\\"\"}").when().patch(runtime("ir1") + API)
            .then().statusCode(200)
            .body("etag", equalTo(etag))
            .body("properties.keySet()", not(contains("autoUpdate")));
        json("{}").when().patch(runtime("ir1") + API).then().statusCode(200);
        action("ir1", "getStatus").then().statusCode(200)
            .body("properties.typeProperties.autoUpdate", equalTo("Off"))
            .body("properties.typeProperties.updateDelayOffset", equalTo("PT3H"));
    }

    @Test
    void theManagedNetworkIsNamedDefaultAndKeepsItsId() {
        given().when().get(NETWORK + API).then().statusCode(404)
            .body("error.code", equalTo("NotFound"))
            .body("error.target", equalTo(FACTORY + "/managedvirtualnetworks/default"));
        json("{\"properties\": {}}").when().put(FACTORY + "/managedVirtualNetworks/other" + API)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidMVNetName"))
            .body("error.message", equalTo("Managed virtual network name must be 'default'."));

        Response created = json("{\"properties\": {}}").when().put(NETWORK + API);
        created.then().statusCode(200)
            .body("id", equalTo(FACTORY + "/managedvirtualnetworks/default"))
            .body("name", equalTo("default"))
            .body("type", equalTo("Microsoft.DataFactory/factories/managedvirtualnetworks"))
            .body("properties.vNetId", matchesPattern("[0-9a-f-]{36}"))
            .body("properties.preventDataExfiltration", equalTo(false))
            .body("properties.alias", equalTo("Adf-One"));
        json("{\"properties\": {}}").when().put(NETWORK + API).then().statusCode(200)
            .body("properties.vNetId", equalTo(created.path("properties.vNetId")))
            .body("etag", not(equalTo(created.path("etag"))));
        given().when().get(FACTORY + "/managedVirtualNetworks" + API).then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].name", equalTo("default"));

        given().when().delete(NETWORK + API).then().statusCode(200);
        given().when().delete(NETWORK + API).then().statusCode(204);
        given().when().get(NETWORK + API).then().statusCode(404);
    }

    @Test
    void aManagedNetworkNeedsItsFactory() {
        given().when().get(MISSING_FACTORY + "/managedVirtualNetworks" + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", containsString("'Microsoft.DataFactory/factories/Adf-One-none'"));
    }

    @Test
    void aRuntimeInTheManagedNetworkNeedsThatNetwork() {
        String body = "{\"properties\": {\"type\": \"Managed\", \"managedVirtualNetwork\": {\"type\": "
            + "\"ManagedVirtualNetworkReference\", \"referenceName\": \"default\"}}}";
        putRuntime("az1", body).then().statusCode(400)
            .body("error.code", equalTo("ManagedVNetReferencedNotExist"))
            .body("error.message", equalTo("Invalid reference to the managed Virtual Network 'default'. The managed "
                + "Virtual Network does not exist."));

        String vNetId = json("{\"properties\": {}}").when().put(NETWORK + API).path("properties.vNetId");
        putRuntime("az1", body).then().statusCode(200)
            .body("properties.managedVirtualNetwork.referenceName", equalTo("default"))
            .body("properties.managedVirtualNetwork.id", equalTo(vNetId));
    }

    @Test
    void deletingTheFactoryDeletesWhatItHolds() {
        String sibling = FACTORY + "-two";
        json("{\"location\": \"eastus2\"}").when().put(sibling + API).then().statusCode(200);
        json(SELF_HOSTED).when().put(sibling + "/integrationRuntimes/ir1" + API).then().statusCode(200);
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        json("{\"properties\": {}}").when().put(NETWORK + API).then().statusCode(200);

        given().when().delete(FACTORY + API).then().statusCode(200);
        given().when().get(runtime("ir1") + API).then().statusCode(404)
            .body("error.code", equalTo("ParentResourceNotFound"));

        json("{\"location\": \"eastus2\"}").when().put(FACTORY + API).then().statusCode(200);
        given().when().get(FACTORY + "/integrationRuntimes" + API).then().statusCode(200).body("value", empty());
        given().when().get(FACTORY + "/managedVirtualNetworks" + API).then().statusCode(200).body("value", empty());
        given().when().get(sibling + "/integrationRuntimes" + API).then().body("value", hasSize(1));
    }

    @Test
    void aResetForgetsWhatAFactoryHeld() {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        json("{\"properties\": {}}").when().put(NETWORK + API).then().statusCode(200);

        createFactory();

        given().when().get(FACTORY + "/integrationRuntimes" + API).then().statusCode(200).body("value", empty());
        given().when().get(FACTORY + "/managedVirtualNetworks" + API).then().statusCode(200).body("value", empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "nodes/node1", "getStatus/extra"})
    void anActionThatIsNotServedIsNotFound(String action) {
        putRuntime("ir1", SELF_HOSTED).then().statusCode(200);
        action("ir1", action).then().statusCode(404).body("error.message", containsString(action));
        given().when().get(runtime("ir1") + "/getStatus" + API).then().statusCode(405);
    }
}
