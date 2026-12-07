package io.floci.az.services.cognitiveservices;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code Microsoft.CognitiveServices} management plane. The expected bodies are the ones Azure answered in the az
 * CLI's {@code cognitiveservices} test recordings and the 2026-03-01 spec examples, so these pin property names,
 * casing and defaults, not just status codes.
 */
@QuarkusTest
@DisplayName("Microsoft.CognitiveServices: accounts, keys, deployments and soft delete")
class CognitiveServicesArmServiceTest {

    private static final String SUB = "5ea4c400-0000-4000-8000-00000000c0c5";
    private static final String API = "?api-version=2026-03-01";
    private static final String KEY_PATTERN = "[0-9a-f]{32}";
    /** The body {@code az cognitiveservices account create --kind OpenAI} sends without a custom domain. */
    private static final String OPENAI_BODY = """
            {"kind": "OpenAI", "sku": {"name": "S0"}, "location": "JAPANEAST", "properties": {}}""";
    /** The body {@code az cognitiveservices account create --custom-domain} sends for Form Recognizer. */
    private static final String FORM_RECOGNIZER_BODY = """
            {"kind": "FormRecognizer", "sku": {"name": "S0"}, "location": "SOUTHCENTRALUS",
             "properties": {"customSubDomainName": "csclitest000003"}}""";
    /** What azurerm sends for an {@code azurerm_cognitive_account} with {@code custom_subdomain_name}. */
    private static final String AZURERM_OPENAI_BODY = """
            {"kind": "OpenAI", "sku": {"name": "S0"}, "location": "eastus", "tags": {"env": "test"},
             "properties": {"customSubDomainName": "aoai-demo", "publicNetworkAccess": "Enabled",
                            "disableLocalAuth": false, "restrictOutboundNetworkAccess": false}}""";
    /** The body {@code az cognitiveservices account deployment create} sends. */
    private static final String DEPLOYMENT_BODY = """
            {"sku": {"name": "Standard", "capacity": 1},
             "properties": {"model": {"format": "OpenAI", "name": "gpt-35-turbo", "version": "0125"}}}""";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String accounts(String rg) {
        return "/subscriptions/" + SUB + "/resourceGroups/" + rg + "/providers/Microsoft.CognitiveServices/accounts";
    }

    private static String account(String rg, String name) {
        return accounts(rg) + "/" + name;
    }

    private static String deletedAccount(String location, String rg, String name) {
        return "/subscriptions/" + SUB + "/providers/Microsoft.CognitiveServices/locations/" + location
            + "/resourceGroups/" + rg + "/deletedAccounts/" + name;
    }

    private static Response put(String path, String body) {
        return given().contentType("application/json").body(body).when().put(path + API);
    }

    @Test
    void creatingAnAccountWithoutACustomDomainAnswersTheRegionalEndpoint() {
        put(account("rg", "cs_cli_test_000002"), OPENAI_BODY).then().statusCode(201)
            .body("id", equalTo(account("rg", "cs_cli_test_000002")))
            .body("name", equalTo("cs_cli_test_000002"))
            .body("type", equalTo("Microsoft.CognitiveServices/accounts"))
            .body("location", equalTo("JAPANEAST"))
            .body("kind", equalTo("OpenAI"))
            .body("sku.name", equalTo("S0"))
            .body("etag", notNullValue())
            .body("properties.endpoint", equalTo("https://japaneast.api.cognitive.microsoft.com/"))
            .body("properties.internalId", matchesPattern("[0-9a-f]{32}"))
            .body("properties.dateCreated", notNullValue())
            .body("properties.isMigrated", equalTo(false))
            .body("properties.publicNetworkAccess", equalTo("Enabled"))
            .body("properties.privateEndpointConnections", empty())
            .body("properties.endpoints.'OpenAI Language Model Instance API'",
                equalTo("https://japaneast.api.cognitive.microsoft.com/"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("$", not(hasKey("_keys")));
    }

    @Test
    void anOpenAiAccountWithACustomDomainLivesUnderTheOpenAiSuffix() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201)
            .body("location", equalTo("eastus"))
            .body("tags.env", equalTo("test"))
            .body("properties.customSubDomainName", equalTo("aoai-demo"))
            .body("properties.endpoint", equalTo("https://aoai-demo.openai.azure.com/"))
            .body("properties.disableLocalAuth", equalTo(false))
            .body("properties.restrictOutboundNetworkAccess", equalTo(false));
    }

    @Test
    void anyOtherKindWithACustomDomainLivesUnderTheCognitiveServicesSuffix() {
        put(account("rg", "cs_cli_test_000002"), FORM_RECOGNIZER_BODY).then().statusCode(201)
            .body("location", equalTo("SOUTHCENTRALUS"))
            .body("properties.endpoint", equalTo("https://csclitest000003.cognitiveservices.azure.com/"))
            .body("properties.endpoints.FormRecognizer",
                equalTo("https://csclitest000003.cognitiveservices.azure.com/"));
    }

    @Test
    void aRePutUpdatesTheAccountAndKeepsWhatItWasCreatedWith() {
        Response created = put(account("rg", "aoai"), AZURERM_OPENAI_BODY);
        String key1 = given().post(account("rg", "aoai") + "/listKeys" + API).jsonPath().getString("key1");
        Response updated = put(account("rg", "aoai"), AZURERM_OPENAI_BODY.replace("\"test\"", "\"prod\""));
        updated.then().statusCode(200).body("tags.env", equalTo("prod"));
        assertEquals(created.jsonPath().getString("properties.internalId"),
            updated.jsonPath().getString("properties.internalId"));
        assertEquals(created.jsonPath().getString("properties.dateCreated"),
            updated.jsonPath().getString("properties.dateCreated"));
        assertEquals(key1, given().post(account("rg", "aoai") + "/listKeys" + API).jsonPath().getString("key1"));
    }

    @Test
    void getAndListAnswerTheStoredAccount() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        given().get(account("rg", "aoai") + API).then().statusCode(200)
            .body("properties.endpoint", equalTo("https://aoai-demo.openai.azure.com/"))
            .body("$", not(hasKey("_keys")));
        given().get(accounts("rg") + API).then().statusCode(200)
            .body("value", hasSize(1)).body("value[0].name", equalTo("aoai"));
        given().get("/subscriptions/" + SUB + "/providers/Microsoft.CognitiveServices/accounts" + API).then()
            .statusCode(200).body("value.name", hasItem("aoai"));
        given().get(account("rg", "missing") + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void patchMergesTagsAndSettings() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        given().contentType("application/json")
            .body("{\"tags\": {\"team\": \"ml\"}, \"properties\": {\"publicNetworkAccess\": \"Disabled\"}}")
            .when().patch(account("rg", "aoai") + API).then().statusCode(200)
            .body("tags.team", equalTo("ml"))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("properties.customSubDomainName", equalTo("aoai-demo"));
    }

    @Test
    void listKeysAndRegenerateKeyAnswerBothKeys() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        Response keys = given().post(account("rg", "aoai") + "/listKeys" + API);
        keys.then().statusCode(200)
            .body("key1", matchesPattern(KEY_PATTERN))
            .body("key2", matchesPattern(KEY_PATTERN));
        Response regenerated = given().contentType("application/json").body("{\"keyName\": \"Key2\"}")
            .when().post(account("rg", "aoai") + "/regenerateKey" + API);
        regenerated.then().statusCode(200);
        assertEquals(keys.jsonPath().getString("key1"), regenerated.jsonPath().getString("key1"));
        assertNotEquals(keys.jsonPath().getString("key2"), regenerated.jsonPath().getString("key2"));
        given().contentType("application/json").body("{\"keyName\": \"Key3\"}")
            .when().post(account("rg", "aoai") + "/regenerateKey" + API).then().statusCode(400);
    }

    @Test
    void aDeploymentAnswersTheModelAndTheDefaultsAzureFillsIn() {
        put(account("rg", "cs_cli_test_000002"), OPENAI_BODY).then().statusCode(201);
        String deployment = account("rg", "cs_cli_test_000002") + "/deployments/dpy";
        given().get(account("rg", "cs_cli_test_000002") + "/deployments" + API).then().statusCode(200)
            .body("value", empty());
        put(deployment, DEPLOYMENT_BODY).then().statusCode(201)
            .body("id", equalTo(deployment))
            .body("type", equalTo("Microsoft.CognitiveServices/accounts/deployments"))
            .body("name", equalTo("dpy"))
            .body("sku.name", equalTo("Standard"))
            .body("sku.capacity", equalTo(1))
            .body("properties.model.format", equalTo("OpenAI"))
            .body("properties.model.name", equalTo("gpt-35-turbo"))
            .body("properties.model.version", equalTo("0125"))
            .body("properties.versionUpgradeOption", equalTo("OnceNewDefaultVersionAvailable"))
            .body("properties.currentCapacity", equalTo(1))
            .body("properties.provisioningState", equalTo("Succeeded"));
        put(deployment, DEPLOYMENT_BODY.replace("\"capacity\": 1", "\"capacity\": 5")).then().statusCode(200)
            .body("properties.currentCapacity", equalTo(5));
        given().get(deployment + API).then().statusCode(200).body("sku.capacity", equalTo(5));
        given().get(account("rg", "cs_cli_test_000002") + "/deployments" + API).then().statusCode(200)
            .body("value", hasSize(1));
        given().delete(deployment + API).then().statusCode(200);
        given().get(deployment + API).then().statusCode(404);
    }

    @Test
    void aDeploymentNeedsItsAccount() {
        put(account("rg", "missing") + "/deployments/dpy", DEPLOYMENT_BODY).then().statusCode(404)
            .body("error.code", equalTo("ParentResourceNotFound"));
    }

    @Test
    void deletingAnAccountLeavesADeletedAccountThatCanBeRestored() {
        put(account("rg", "cs_cli_test_000002"), FORM_RECOGNIZER_BODY).then().statusCode(201);
        String key1 = given().post(account("rg", "cs_cli_test_000002") + "/listKeys" + API)
            .jsonPath().getString("key1");
        given().delete(account("rg", "cs_cli_test_000002") + API).then().statusCode(200);
        given().get(account("rg", "cs_cli_test_000002") + API).then().statusCode(404);

        String deleted = deletedAccount("SOUTHCENTRALUS", "rg", "cs_cli_test_000002");
        given().get(deleted + API).then().statusCode(200)
            .body("name", equalTo("cs_cli_test_000002"))
            .body("type", equalTo("Microsoft.CognitiveServices/deletedAccounts"))
            .body("kind", equalTo("FormRecognizer"))
            .body("location", equalTo("SOUTHCENTRALUS"))
            .body("properties.customSubDomainName", equalTo("csclitest000003"))
            .body("properties.deletionDate", notNullValue())
            .body("properties.scheduledPurgeDate", notNullValue());
        given().get("/subscriptions/" + SUB + "/providers/Microsoft.CognitiveServices/deletedAccounts" + API).then()
            .statusCode(200).body("value.name", hasItem("cs_cli_test_000002"));

        put(account("rg", "cs_cli_test_000002"), "{\"location\": \"SOUTHCENTRALUS\", \"properties\": {\"restore\": true}}")
            .then().statusCode(201)
            .body("kind", equalTo("FormRecognizer"))
            .body("properties.customSubDomainName", equalTo("csclitest000003"))
            .body("properties.endpoint", equalTo("https://csclitest000003.cognitiveservices.azure.com/"))
            .body("properties", not(hasKey("restore")))
            .body("properties", not(hasKey("deletionDate")));
        assertEquals(key1, given().post(account("rg", "cs_cli_test_000002") + "/listKeys" + API)
            .jsonPath().getString("key1"));
        given().get(deleted + API).then().statusCode(404);
    }

    @Test
    void purgingADeletedAccountRemovesIt() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        given().delete(account("rg", "aoai") + API).then().statusCode(200);
        String deleted = deletedAccount("eastus", "rg", "aoai");
        given().delete(deleted + API).then().statusCode(200);
        given().get(deleted + API).then().statusCode(404);
        given().delete(deleted + API).then().statusCode(404);
    }

    @Test
    void deletingAnAccountRemovesItsDeployments() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        put(account("rg", "aoai") + "/deployments/chat", DEPLOYMENT_BODY).then().statusCode(201);
        given().delete(account("rg", "aoai") + API).then().statusCode(200);
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        given().get(account("rg", "aoai") + "/deployments" + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void theGenericListingShowsAccountsOnly() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        put(account("rg", "aoai") + "/deployments/chat", DEPLOYMENT_BODY).then().statusCode(201);
        given().get("/subscriptions/" + SUB + "/resourceGroups/rg/resources?api-version=2021-04-01").then()
            .statusCode(200)
            .body("value.type", hasItem("Microsoft.CognitiveServices/accounts"))
            .body("value.type", not(hasItem("Microsoft.CognitiveServices/accounts/deployments")));
    }

    @Test
    void aUserAssignedIdentityAnswersTheIdsOfTheManagedIdentity() {
        String uami = "/subscriptions/" + SUB + "/resourceGroups/rg"
            + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/aoai-uami";
        Map<String, String> ids = given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(uami + "?api-version=2024-11-30")
            .then().statusCode(anyOf(is(200), is(201)))
            .extract().path("properties");
        String body = AZURERM_OPENAI_BODY.replace("\"tags\":", "\"identity\": {\"type\": \"UserAssigned\", "
            + "\"userAssignedIdentities\": {\"" + uami + "\": {}}}, \"tags\":");

        put(account("rg", "aoai"), body).then().statusCode(201)
            .body("identity.type", equalTo("UserAssigned"))
            .body("identity.userAssignedIdentities.'" + uami + "'.principalId", equalTo(ids.get("principalId")))
            .body("identity.userAssignedIdentities.'" + uami + "'.clientId", equalTo(ids.get("clientId")));
        put(account("rg", "aoai"), body).then().statusCode(200)
            .body("identity.userAssignedIdentities.'" + uami + "'.principalId", equalTo(ids.get("principalId")));
    }

    @Test
    void aSystemAssignedIdentityKeepsItsPrincipalAndTakesTheSubscriptionsTenant() {
        String tenant = given().get("/subscriptions/" + SUB + "?api-version=2022-12-01").then().statusCode(200)
            .extract().path("tenantId");
        String body = AZURERM_OPENAI_BODY.replace("\"tags\":", "\"identity\": {\"type\": \"SystemAssigned\"}, \"tags\":");
        String principal = put(account("rg", "aoai"), body).then().statusCode(201)
            .body("identity.tenantId", equalTo(tenant))
            .extract().path("identity.principalId");
        put(account("rg", "aoai"), body).then().statusCode(200)
            .body("identity.principalId", equalTo(principal));
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(200)
            .body("identity.principalId", equalTo(principal));
    }

    /** A deployment write racing its account's delete never leaves a deployment under a missing account. */
    @Test
    void deploymentWritesRacingAnAccountDeleteLeaveNoOrphans() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 15; round++) {
                put(account("rg", "race"), AZURERM_OPENAI_BODY.replace("aoai-demo", "race")).then()
                    .statusCode(anyOf(is(200), is(201)));
                List<Future<Integer>> results = pool.invokeAll(List.of(
                    () -> put(account("rg", "race") + "/deployments/chat", DEPLOYMENT_BODY).statusCode(),
                    () -> given().delete(account("rg", "race") + API).statusCode()));
                for (Future<Integer> result : results) {
                    assertTrue(result.get() < 500, "status " + result.get());
                }
                put(account("rg", "race"), AZURERM_OPENAI_BODY.replace("aoai-demo", "race")).then()
                    .statusCode(201);
                given().get(account("rg", "race") + "/deployments" + API).then().statusCode(200)
                    .body("value", empty());
                given().delete(account("rg", "race") + API).then().statusCode(200);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** A malformed identity is refused, never read as {@code None}: the account keeps its identity and principal. */
    @Test
    void aMalformedIdentityIsRefusedAndTheStoredOneKept() {
        String body = AZURERM_OPENAI_BODY.replace("\"tags\":", "\"identity\": {\"type\": \"SystemAssigned\"}, \"tags\":");
        String principal = put(account("rg", "aoai"), body).then().statusCode(201)
            .extract().path("identity.principalId");
        given().contentType("application/json").body("{\"identity\": \"SystemAssigned\"}")
            .when().patch(account("rg", "aoai") + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY.replace("\"tags\":",
                "\"identity\": {\"type\": \"SystemAssignd\"}, \"tags\":"))
            .then().statusCode(400);
        given().get(account("rg", "aoai") + API).then().statusCode(200)
            .body("identity.principalId", equalTo(principal));
    }

    /** Broken JSON is refused before anything is written, so the account and deployment keep their settings. */
    @Test
    void brokenJsonIsRefusedAndNothingIsReset() {
        put(account("rg", "aoai"), AZURERM_OPENAI_BODY).then().statusCode(201);
        put(account("rg", "aoai") + "/deployments/chat", DEPLOYMENT_BODY).then().statusCode(201);

        put(account("rg", "aoai"), "{\"properties\":").then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));
        given().contentType("application/json").body("{\"tags\":").when().patch(account("rg", "aoai") + API)
            .then().statusCode(400);
        put(account("rg", "aoai") + "/deployments/chat", "{\"sku\":").then().statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));

        given().get(account("rg", "aoai") + API).then().statusCode(200)
            .body("properties.customSubDomainName", equalTo("aoai-demo"))
            .body("tags.env", equalTo("test"));
        given().get(account("rg", "aoai") + "/deployments/chat" + API).then().statusCode(200)
            .body("properties.model.name", equalTo("gpt-35-turbo"));
    }
}
