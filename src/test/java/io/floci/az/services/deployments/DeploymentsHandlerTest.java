package io.floci.az.services.deployments;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Microsoft.Resources/deployments} end to end: a template whose resources reach the real storage and network
 * handlers through internal dispatch, with outputs that read them back live.
 */
@QuarkusTest
@DisplayName("Deployments: resource-group template deployments")
class DeploymentsHandlerTest {

    private static final String SUB = "7a1d0000-0000-4000-8000-0000000000f1";
    private static final String RG = "/subscriptions/" + SUB + "/resourceGroups/rg-deploy";
    private static final String DEPLOYMENTS = RG + "/providers/Microsoft.Resources/deployments";
    private static final String API = "?api-version=2025-04-01";
    private static final String ACCOUNT = RG + "/providers/Microsoft.Storage/storageAccounts/deploysa0001";
    private static final String SUBNET = RG + "/providers/Microsoft.Network/virtualNetworks/vnet1/subnets/default";

    /** A storage account with a container, and a virtual network with a subnet; the az CLI may send comments. */
    private static final String DEPLOYMENT = """
        {"properties": {"mode": "Incremental",
          "parameters": {"accountName": {"value": "deploysa0001"}},
          "template": {
            // the az CLI splices the raw template file, comments included
            "$schema": "https://schema.management.azure.com/schemas/2019-04-01/deploymentTemplate.json#",
            "contentVersion": "1.0.0.0",
            "parameters": {"accountName": {"type": "string"},
                           "location": {"type": "string", "defaultValue": "[resourceGroup().location]"}},
            "variables": {"vnetName": "vnet1"},
            "resources": [
              {"type": "Microsoft.Storage/storageAccounts/blobServices/containers", "apiVersion": "2023-01-01",
               "name": "[concat(parameters('accountName'), '/default/logs')]",
               "dependsOn": ["[resourceId('Microsoft.Storage/storageAccounts', parameters('accountName'))]"],
               "properties": {}},
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
               "name": "[parameters('accountName')]", "location": "[parameters('location')]",
               "kind": "StorageV2", "sku": {"name": "Standard_LRS"}},
              {"type": "Microsoft.Network/virtualNetworks", "apiVersion": "2023-05-01",
               "name": "[variables('vnetName')]", "location": "[parameters('location')]",
               "properties": {"addressSpace": {"addressPrefixes": ["10.0.0.0/16"]}}},
              {"type": "Microsoft.Network/virtualNetworks/subnets", "apiVersion": "2023-05-01",
               "name": "[concat(variables('vnetName'), '/default')]",
               "dependsOn": ["[variables('vnetName')]"],
               "properties": {"addressPrefix": "10.0.1.0/24"}},
            ],
            "outputs": {
              "blobEndpoint": {"type": "string",
                               "value": "[reference(parameters('accountName')).primaryEndpoints.blob]"},
              "subnetId": {"type": "string",
                           "value": "[resourceId('Microsoft.Network/virtualNetworks/subnets', variables('vnetName'), 'default')]"},
              "label": {"type": "string", "value": "[concat('sa-', parameters('accountName'))]"}}}}}
        """;

    private static RequestSpecification json(String body) {
        return given().contentType("application/json").body(body);
    }

    /**
     * Polls the {@code Azure-AsyncOperation} URL a PUT answered until the run ends, as a client does, and returns
     * the terminal status.
     */
    private static String awaitTerminal(Response accepted) throws InterruptedException {
        String statusUrl = accepted.header("Azure-AsyncOperation");
        assertNotNull(statusUrl, "a PUT answers an Azure-AsyncOperation header");
        String path = URI.create(statusUrl).getRawPath() + "?" + URI.create(statusUrl).getRawQuery();
        for (int attempt = 0; attempt < 200; attempt++) {
            Response poll = given().when().get(path);
            poll.then().statusCode(200);
            String status = poll.path("status");
            if (!status.equals("Accepted") && !status.equals("Running")) {
                assertNull(poll.header("Retry-After"), "a final status asks for no further poll");
                return status;
            }
            assertEquals("1", poll.header("Retry-After"), "a status that is not final asks for a short poll");
            Thread.sleep(50);
        }
        throw new AssertionError("the deployment did not finish: " + statusUrl);
    }

    private static Response put(String name, String body) {
        return json(body).when().put(DEPLOYMENTS + "/" + name + API);
    }

    @BeforeEach
    void group() {
        given().post("/_floci/state/reset").then().statusCode(200);
        json("{\"location\":\"westeurope\"}").when().put(RG + "?api-version=2021-04-01").then().statusCode(201);
    }

    @Test
    void aPutIsAcceptedAndPolledThroughItsAsyncOperationAsAzureRecordsIt() throws Exception {
        Response accepted = put("dep0", DEPLOYMENT);

        accepted.then().statusCode(201)
            .header("Retry-After", equalTo("1"))
            .header("Azure-AsyncOperation", containsString("/deployments/dep0/operationStatuses/"))
            .body("properties.provisioningState", equalTo("Accepted"))
            .body("properties.providers", hasSize(0))
            .body("properties.dependencies", hasSize(0));
        assertTrue(accepted.header("Azure-AsyncOperation").matches(".*/operationStatuses/\\d{20}\\?api-version=2025-04-01"),
            accepted.header("Azure-AsyncOperation"));
        assertEquals("Succeeded", awaitTerminal(accepted));
    }

    @Test
    void aDeploymentCreatesEveryResourceAndAnswersItsOutputs() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("dep1", DEPLOYMENT)));

        given().when().get(DEPLOYMENTS + "/dep1" + API).then().statusCode(200)
            .body("id", equalTo(DEPLOYMENTS + "/dep1"))
            .body("type", equalTo("Microsoft.Resources/deployments"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.mode", equalTo("Incremental"))
            .body("properties.parameters.accountName.value", equalTo("deploysa0001"))
            .body("properties.parameters.location.value", equalTo("westeurope"))
            .body("properties.outputs.subnetId.value", equalTo(SUBNET))
            .body("properties.outputs.label.value", equalTo("sa-deploysa0001"))
            .body("properties.outputResources", hasSize(4));

        String blob = given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(200)
            .body("location", equalTo("westeurope"))
            .extract().path("properties.primaryEndpoints.blob");
        given().when().get(DEPLOYMENTS + "/dep1" + API).then().statusCode(200)
            .body("properties.outputs.blobEndpoint.value", equalTo(blob));
        given().when().get(SUBNET + "?api-version=2023-05-01").then().statusCode(200)
            .body("properties.addressPrefix", equalTo("10.0.1.0/24"));
    }

    @Test
    void theAzCliBodyWithItsUnquotedTemplateKeyIsAccepted() {
        // What JsonCTemplatePolicy sends: the JSON of the other properties, then ", template:" and the raw file.
        String body = "{\"properties\": {\"mode\": \"Incremental\", \"parameters\": {\"accountName\": "
            + "{\"value\": \"deploysa0001\"}}, template:{\r\n  // raw file text\r\n  \"contentVersion\": \"1.0.0.0\",\r\n"
            + "  \"parameters\": {\"accountName\": {\"type\": \"string\"}},\r\n  \"resources\": []\r\n}}}";

        json(body).when().post(DEPLOYMENTS + "/azcli/validate" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.parameters.accountName.value", equalTo("deploysa0001"));
    }

    @Test
    void validateChecksWithoutCreatingAnything() {
        json(DEPLOYMENT).when().post(DEPLOYMENTS + "/dep2/validate" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.validatedResources", hasSize(4))
            .body("properties.validatedResources[0].id", equalTo(ACCOUNT));
        given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(404);
        given().when().get(DEPLOYMENTS + "/dep2" + API).then().statusCode(404)
            .body("error.code", equalTo("DeploymentNotFound"));
    }

    @Test
    void aTemplateErrorIsA400ThatCreatesNothing() {
        json("{\"properties\": {\"mode\": \"Incremental\", \"template\": {\"resources\": [{\"type\": "
            + "\"Microsoft.Storage/storageAccounts\", \"apiVersion\": \"2023-01-01\", \"name\": \"[parameters('x')]\"}]}}}")
            .when().put(DEPLOYMENTS + "/bad" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidTemplate"))
            .body("error.message", startsWith("Deployment template validation failed: "));
        json("{\"properties\": {\"mode\": \"Complete\", \"template\": {}}}")
            .when().post(DEPLOYMENTS + "/bad/validate" + API).then().statusCode(400)
            .body("error.code", equalTo("DeploymentModeNotSupported"));
        given().when().get(DEPLOYMENTS + "/bad" + API).then().statusCode(404);
    }

    @Test
    void aFailingResourceFailsTheDeploymentWithAzuresError() throws Exception {
        Response accepted = put("failing", """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "BAD_NAME!",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}]}}}
            """);
        assertEquals("Failed", awaitTerminal(accepted));

        String statusUrl = accepted.header("Azure-AsyncOperation");
        given().when().get(URI.create(statusUrl).getRawPath() + API).then().statusCode(200)
            .body("status", equalTo("Failed"))
            .body("error.code", equalTo("DeploymentFailed"));
        given().when().get(DEPLOYMENTS + "/failing" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Failed"))
            .body("properties.error.code", equalTo("DeploymentFailed"))
            .body("properties.error.details[0].code", notNullValue())
            .body("properties.error.details[0].target",
                equalTo(RG + "/providers/Microsoft.Storage/storageAccounts/BAD_NAME!"));
    }

    @Test
    void exportListHeadAndDelete() throws Exception {
        Response first = put("dep3", DEPLOYMENT);
        first.then().statusCode(201);
        assertEquals("Succeeded", awaitTerminal(first));
        Response again = put("dep3", DEPLOYMENT);
        again.then().statusCode(200);
        assertEquals("Succeeded", awaitTerminal(again));

        given().when().post(DEPLOYMENTS + "/dep3/exportTemplate" + API).then().statusCode(200)
            .body("template.contentVersion", equalTo("1.0.0.0"))
            .body("template.variables.vnetName", equalTo("vnet1"));
        given().when().get(DEPLOYMENTS + API).then().statusCode(200)
            .body("value.name", contains("dep3"));
        given().queryParam("$filter", "provisioningState eq 'Failed'")
            .when().get(DEPLOYMENTS + API).then().statusCode(200)
            .body("value", hasSize(0));
        given().queryParam("$filter", "provisioningState eq 'Succeeded'")
            .when().get(DEPLOYMENTS + API).then().statusCode(200)
            .body("value.name", contains("dep3"));
        given().when().head(DEPLOYMENTS + "/dep3" + API).then().statusCode(204);

        given().when().delete(DEPLOYMENTS + "/dep3" + API).then().statusCode(204);

        given().when().head(DEPLOYMENTS + "/dep3" + API).then().statusCode(404);
        given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(200);
    }

    @Test
    void operationsAreListedInBothPathFormsAndReadOneByOne() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("ops", DEPLOYMENT)));

        String withoutProvider = RG + "/deployments/ops/operations" + API;
        Response list = given().when().get(withoutProvider);
        list.then().statusCode(200)
            .body("value", hasSize(5))
            .body("value[0].properties.provisioningOperation", equalTo("Create"))
            .body("value[0].properties.provisioningState", equalTo("Succeeded"))
            .body("value[0].properties.statusCode", equalTo("OK"))
            .body("value[0].properties.targetResource.id", equalTo(ACCOUNT))
            .body("value[0].properties.targetResource.resourceType", equalTo("Microsoft.Storage/storageAccounts"))
            .body("value[4].properties.provisioningOperation", equalTo("EvaluateDeploymentOutput"))
            .body("value[0].id", startsWith(DEPLOYMENTS + "/ops/operations/"));
        String operationId = list.path("value[0].operationId");

        given().when().get(DEPLOYMENTS + "/ops/operations" + API).then().statusCode(200)
            .body("value", hasSize(5));
        given().when().get(RG + "/deployments/ops/operations/" + operationId + API).then().statusCode(200)
            .body("operationId", equalTo(operationId))
            .body("properties.targetResource.resourceName", equalTo("deploysa0001"));
        given().when().get(DEPLOYMENTS + "/ops/operations/0000000000000000" + API).then().statusCode(404)
            .body("error.code", equalTo("DeploymentOperationNotFound"));
        given().when().get(RG + "/deployments/missing/operations" + API).then().statusCode(404)
            .body("error.code", equalTo("DeploymentNotFound"));
    }

    @Test
    void aFailedOperationCarriesTheProvidersStatusAndError() throws Exception {
        assertEquals("Failed", awaitTerminal(put("failop", """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "BAD_NAME!",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}]}}}
            """)));

        given().when().get(RG + "/deployments/failop/operations" + API).then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].properties.provisioningState", equalTo("Failed"))
            .body("value[0].properties.statusCode", equalTo("BadRequest"))
            .body("value[0].properties.statusMessage.status", equalTo("Failed"))
            .body("value[0].properties.statusMessage.error.code", notNullValue());
    }

    @Test
    void listsPageWithTopAndANextLink() throws Exception {
        for (String name : new String[] {"page1", "page2", "page3"}) {
            assertEquals("Succeeded", awaitTerminal(put(name, DEPLOYMENT)));
        }

        Response first = given().queryParam("$top", 2).when().get(DEPLOYMENTS + API);
        first.then().statusCode(200).body("value.name", contains("page1", "page2"));
        String next = first.path("nextLink");
        assertNotNull(next);
        assertTrue(next.contains("$skiptoken=2"), next);
        given().when().get(URI.create(next).getRawPath() + "?" + URI.create(next).getRawQuery()).then().statusCode(200)
            .body("value.name", contains("page3"))
            .body("nextLink", nullValue());
        given().when().get(DEPLOYMENTS + API).then().statusCode(200)
            .body("value", hasSize(3))
            .body("nextLink", nullValue());
    }

    @Test
    void onlyARunningDeploymentCanBeCanceled() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("dep4", DEPLOYMENT)));

        given().when().post(DEPLOYMENTS + "/dep4/cancel" + API).then().statusCode(409)
            .body("error.code", equalTo("DeploymentNotActive"));
        given().when().post(DEPLOYMENTS + "/none/cancel" + API).then().statusCode(404)
            .body("error.code", equalTo("DeploymentNotFound"));
        given().when().get(DEPLOYMENTS + "/dep4/operationStatuses/00000000000000000000" + API).then().statusCode(404);
    }

    /** The issue's template: a vault URI built from {@code environment().suffixes.keyvaultDns}. */
    private static final String ENVIRONMENT_DEPLOYMENT = """
        {"properties": {"mode": "Incremental", "template": {
          "resources": [],
          "outputs": {
            "vaultUri": {"type": "string", "value": "[concat('https://kv-repro', environment().suffixes.keyvaultDns)]"},
            "suffixes": {"type": "object", "value": "[environment().suffixes]"}}}}}
        """;

    @Test
    void environmentSuffixesTakeArmsShapeWithTheLeadingDotOnHostSuffixes() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("env", ENVIRONMENT_DEPLOYMENT)));

        given().when().get(DEPLOYMENTS + "/env" + API).then().statusCode(200)
            .body("properties.outputs.vaultUri.value", equalTo("https://kv-repro.vault.azure.net"))
            .body("properties.outputs.suffixes.value.keyvaultDns", equalTo(".vault.azure.net"))
            .body("properties.outputs.suffixes.value.sqlServerHostname", equalTo(".database.windows.net"))
            .body("properties.outputs.suffixes.value.acrLoginServer", equalTo(".azurecr.io"))
            .body("properties.outputs.suffixes.value.storage", equalTo("core.windows.net"))
            .body("properties.outputs.suffixes.value.azureDatalakeStoreFileSystem", equalTo("azuredatalakestore.net"))
            .body("properties.outputs.suffixes.value.azureDatalakeAnalyticsCatalogAndJob",
                equalTo("azuredatalakeanalytics.net"))
            .body("properties.outputs.suffixes.value.azureFrontDoorEndpointSuffix", equalTo("azurefd.net"))
            .body("properties.outputs.suffixes.value.size()", equalTo(7));
    }

    /** The issue's shapes: a user-assigned identity keyed by its resource id, and a tag key built from a parameter. */
    private static final String EXPRESSION_KEY_DEPLOYMENT = """
        {"properties": {"mode": "Incremental", "template": {
          "parameters": {"suffix": {"type": "string", "defaultValue": "repro"}},
          "resources": [
            {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
             "name": "id-contoso", "location": "westeurope"},
            {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
             "name": "keyexprsa0001", "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"},
             "dependsOn": ["[resourceId('Microsoft.ManagedIdentity/userAssignedIdentities', 'id-contoso')]"],
             "identity": {"type": "UserAssigned", "userAssignedIdentities": {
               "[format('{0}', resourceId('Microsoft.ManagedIdentity/userAssignedIdentities', 'id-contoso'))]": {}}},
             "tags": {"[format('team-{0}', parameters('suffix'))]": "contoso"}}]}}}
        """;

    @Test
    void propertyNamesThatAreExpressionsAreEvaluated() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("keyexpr", EXPRESSION_KEY_DEPLOYMENT)),
            () -> given().when().get(DEPLOYMENTS + "/keyexpr" + API).asString());

        given().when().get(RG + "/providers/Microsoft.Storage/storageAccounts/keyexprsa0001?api-version=2023-01-01")
            .then().statusCode(200)
            .body("tags.team-repro", equalTo("contoso"))
            .body("tags", not(hasKey("[format('team-{0}', parameters('suffix'))]")));
    }

    private static final String SUB_DEPLOYMENTS = "/subscriptions/" + SUB + "/providers/Microsoft.Resources/deployments";

    /** A subscription-scope template that creates a resource group, depending on it by its provider-form id. */
    private static final String SUBSCRIPTION_DEPLOYMENT = """
        {"location": "westeurope", "properties": {"mode": "Incremental", "template": {
          "parameters": {"groupName": {"type": "string", "defaultValue": "rg-from-sub"}},
          "resources": [
            {"type": "Microsoft.Resources/resourceGroups", "apiVersion": "2021-04-01",
             "name": "[parameters('groupName')]", "location": "northeurope", "tags": {"made": "sub"}}],
          "outputs": {
            "groupId": {"type": "string",
                        "value": "[subscriptionResourceId('Microsoft.Resources/resourceGroups', parameters('groupName'))]"},
            "groupLocation": {"type": "string",
                              "value": "[reference(subscriptionResourceId('Microsoft.Resources/resourceGroups', parameters('groupName')), '2021-04-01', 'Full').location]"}}}}}
        """;

    @Test
    void aSubscriptionDeploymentCreatesAResourceGroup() throws Exception {
        Response accepted = json(SUBSCRIPTION_DEPLOYMENT).when().put(SUB_DEPLOYMENTS + "/sub1" + API);
        accepted.then().statusCode(201)
            .body("id", equalTo(SUB_DEPLOYMENTS + "/sub1"))
            .body("location", equalTo("westeurope"));
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(SUB_DEPLOYMENTS + "/sub1" + API).asString());

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-from-sub?api-version=2021-04-01")
            .then().statusCode(200)
            .body("location", equalTo("northeurope"));
        given().when().get(SUB_DEPLOYMENTS + "/sub1" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.outputResources[0].id", equalTo("/subscriptions/" + SUB + "/resourceGroups/rg-from-sub"))
            .body("properties.outputs.groupLocation.value", equalTo("northeurope"));
        given().when().get(SUB_DEPLOYMENTS + "/sub1/operations" + API).then().statusCode(200)
            .body("value[0].properties.targetResource.resourceType", equalTo("Microsoft.Resources/resourceGroups"));
        given().when().get(SUB_DEPLOYMENTS + API).then().statusCode(200).body("value.name", contains("sub1"));
        given().when().get(DEPLOYMENTS + API).then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void aSubscriptionDeploymentNeedsAFixedLocation() throws Exception {
        json(SUBSCRIPTION_DEPLOYMENT.replace("\"location\": \"westeurope\", ", ""))
            .when().put(SUB_DEPLOYMENTS + "/noloc" + API).then().statusCode(400)
            .body("error.code", equalTo("LocationRequired"));
        assertEquals("Succeeded", awaitTerminal(json(SUBSCRIPTION_DEPLOYMENT).when().put(SUB_DEPLOYMENTS + "/fixed" + API)));
        json(SUBSCRIPTION_DEPLOYMENT.replace("westeurope", "eastus"))
            .when().put(SUB_DEPLOYMENTS + "/fixed" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidDeploymentLocation"));
    }

    @Test
    void aSubscriptionDeploymentRefusesResourceGroupTypesAndResourceGroupFunctions() throws Exception {
        json("""
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "subsa0001",
               "location": "westeurope"}]}}}
            """).when().put(SUB_DEPLOYMENTS + "/rgtype" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidTemplate"))
            .body("error.message", containsString("cannot be deployed at subscription scope"));
        Response failed = json("""
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {
              "outputs": {"rg": {"type": "string", "value": "[resourceGroup().name]"}}}}}
            """).when().put(SUB_DEPLOYMENTS + "/rgfn2" + API);
        assertEquals("Failed", awaitTerminal(failed));
        given().when().get(SUB_DEPLOYMENTS + "/rgfn2" + API).then().statusCode(200)
            .body("properties.error.details[0].code", equalTo("InvalidTemplate"))
            .body("properties.error.details[0].message", containsString("subscription-scope deployment has no resource group"));
    }

    /** azd's shape: a subscription template that creates a group, then deploys into it through a module. */
    private static String moduleDeployment(String scope) {
        return """
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {
              "parameters": {"accountName": {"type": "string", "defaultValue": "moduleacct01"}},
              "variables": {"groupName": "rg-module"},
              "resources": [
                {"type": "Microsoft.Resources/resourceGroups", "apiVersion": "2021-04-01",
                 "name": "[variables('groupName')]", "location": "westeurope"},
                {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "storage",
                 "resourceGroup": "[variables('groupName')]",
                 "dependsOn": ["[subscriptionResourceId('Microsoft.Resources/resourceGroups', variables('groupName'))]"],
                 "properties": {"mode": "Incremental", "expressionEvaluationOptions": {"scope": "SCOPE"},
                   PARAMETERS
                   "template": {
                     PARAMETER_DECLARATIONS
                     "resources": [{"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                                    "name": "[parameters('accountName')]", "location": "westeurope",
                                    "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}],
                     "outputs": {"accountId": {"type": "string",
                       "value": "[resourceId('Microsoft.Storage/storageAccounts', parameters('accountName'))]"}}}}}],
              "outputs": {"fromModule": {"type": "string",
                "value": "[reference('storage').outputs.accountId.value]"}}}}}
            """.replace("SCOPE", scope)
            .replace("PARAMETERS", scope.equals("inner")
                ? "\"parameters\": {\"accountName\": {\"value\": \"[parameters('accountName')]\"}}," : "")
            .replace("PARAMETER_DECLARATIONS", scope.equals("inner")
                ? "\"parameters\": {\"accountName\": {\"type\": \"string\"}}," : "");
    }

    @Test
    void aSubscriptionTemplateDeploysIntoItsNewGroupThroughAnInnerModule() throws Exception {
        Response accepted = json(moduleDeployment("inner")).when().put(SUB_DEPLOYMENTS + "/main" + API);
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(SUB_DEPLOYMENTS + "/main" + API).asString());

        String account = "/subscriptions/" + SUB + "/resourceGroups/rg-module/providers/Microsoft.Storage/"
            + "storageAccounts/moduleacct01";
        given().when().get(account + "?api-version=2023-01-01").then().statusCode(200);
        given().when().get(SUB_DEPLOYMENTS + "/main" + API).then().statusCode(200)
            .body("properties.outputs.fromModule.value", equalTo(account));
        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-module/providers/Microsoft.Resources/"
            + "deployments/storage" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.outputs.accountId.value", equalTo(account));
    }

    @Test
    void anOuterModuleUsesTheParentsParameters() throws Exception {
        Response accepted = json(moduleDeployment("outer")).when().put(SUB_DEPLOYMENTS + "/main-outer" + API);
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(SUB_DEPLOYMENTS + "/main-outer" + API).asString());

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-module/providers/Microsoft.Storage/"
            + "storageAccounts/moduleacct01?api-version=2023-01-01").then().statusCode(200);
    }

    @Test
    void calculateTemplateHashAgreesWithTheDeploymentsOwnHash() throws Exception {
        String template = DEPLOYMENT.substring(DEPLOYMENT.indexOf("\"template\": ") + "\"template\": ".length(),
            DEPLOYMENT.lastIndexOf("}}"));
        Response hashed = json(template).when().post("/providers/Microsoft.Resources/calculateTemplateHash" + API);
        hashed.then().statusCode(200)
            .body("minifiedTemplate", startsWith("{\"$SCHEMA\":"));

        assertEquals("Succeeded", awaitTerminal(put("hashed", DEPLOYMENT)));
        given().when().get(DEPLOYMENTS + "/hashed" + API).then().statusCode(200)
            .body("properties.templateHash", equalTo(hashed.path("templateHash")));
    }

    @Test
    void whatIfPredictsCreatesWithoutCreatingAnything() {
        given().contentType("application/json").body(DEPLOYMENT).when().post(DEPLOYMENTS + "/preview/whatIf" + API)
            .then().statusCode(200)
            .body("status", equalTo("Succeeded"))
            .body("properties.changes", hasSize(4))
            // The container is left out: the ARM container GET answers 200 for any container.
            .body("properties.changes.findAll { !it.resourceId.contains('/containers/') }.changeType",
                everyItem(equalTo("Create")))
            .body("properties.changes[0].resourceId", equalTo(ACCOUNT))
            .body("properties.changes[0].after.type", equalTo("Microsoft.Storage/storageAccounts"))
            .body("properties.changes[0].after.location", equalTo("westeurope"));
        given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(404);
        given().when().get(DEPLOYMENTS + "/preview" + API).then().statusCode(404);
    }

    @Test
    void whatIfAfterADeploymentShowsWhatTheTemplateWouldChange() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("base", DEPLOYMENT)));

        given().contentType("application/json").body(DEPLOYMENT).when().post(DEPLOYMENTS + "/base/whatIf" + API)
            .then().statusCode(200)
            .body("properties.changes.find { it.resourceId.endsWith('/virtualNetworks/vnet1') }.changeType",
                equalTo("NoChange"));
        given().contentType("application/json").body(DEPLOYMENT.replace("10.0.0.0/16", "10.9.0.0/16"))
            .when().post(DEPLOYMENTS + "/base/whatIf" + API).then().statusCode(200)
            .body("properties.changes.find { it.resourceId.endsWith('/virtualNetworks/vnet1') }.changeType",
                equalTo("Modify"))
            .body("properties.changes.find { it.resourceId.endsWith('/virtualNetworks/vnet1') }.delta[0].path",
                equalTo("properties.addressSpace.addressPrefixes"));
        given().contentType("application/json")
            .body(DEPLOYMENT.replace("\"mode\": \"Incremental\",",
                "\"mode\": \"Incremental\", \"whatIfSettings\": {\"resultFormat\": \"ResourceIdOnly\"},"))
            .when().post(DEPLOYMENTS + "/base/whatIf" + API).then().statusCode(200)
            .body("properties.changes[0].before", nullValue())
            .body("properties.changes[0].after", nullValue())
            .body("properties.changes[0].resourceId", equalTo(ACCOUNT));
    }

    @Test
    void whatIfMarksANestedDeploymentUnsupported() {
        given().contentType("application/json").body(moduleDeployment("inner"))
            .when().post(SUB_DEPLOYMENTS + "/main/whatIf" + API).then().statusCode(200)
            .body("properties.changes[0].changeType", equalTo("Create"))
            .body("properties.changes[1].changeType", equalTo("Unsupported"))
            .body("properties.changes[1].unsupportedReason", containsString("nested deployment"));
    }

    /** Puts {@code content} in floci's own blob storage and answers its URL, the way a linked template is staged. */
    private static String staged(String name, String content) {
        given().put("/devstoreaccount1/templates?restype=container");
        given().contentType("application/json").header("x-ms-blob-type", "BlockBlob").body(content)
            .when().put("/devstoreaccount1/templates/" + name).then().statusCode(201);
        return "http://localhost:" + RestAssured.port + "/devstoreaccount1/templates/" + name;
    }

    private static final String LINKED_TEMPLATE = """
        {"contentVersion": "1.0.0.0",
         "parameters": {"accountName": {"type": "string"}},
         "resources": [
           {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
            "name": "[parameters('accountName')]", "location": "westeurope", "kind": "StorageV2",
            "sku": {"name": "Standard_LRS"}},
           {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "child",
            "properties": {"mode": "Incremental", "templateLink": {"relativePath": "children/child.json"}}}],
         "outputs": {"name": {"type": "string", "value": "[parameters('accountName')]"}}}
        """;

    @Test
    void aLinkedTemplateAndParameterFileAreDownloadedAndEchoed() throws Exception {
        String template = staged("main.json", LINKED_TEMPLATE);
        staged("children/child.json", """
            {"contentVersion": "1.0.0.0", "resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "linkedchild01",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}]}
            """);
        String parameters = staged("main.parameters.json", """
            {"$schema": "https://schema.management.azure.com/schemas/2019-04-01/deploymentParameters.json#",
             "contentVersion": "1.0.0.0", "parameters": {"accountName": {"value": "linkedmain01"}}}
            """);

        Response accepted = json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"uri\": \""
            + template + "\", \"contentVersion\": \"1.0.0.0\"}, \"parametersLink\": {\"uri\": \"" + parameters + "\"}}}")
            .when().put(DEPLOYMENTS + "/linked" + API);
        accepted.then().statusCode(201).body("properties.templateLink.uri", equalTo(template));
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(DEPLOYMENTS + "/linked" + API).asString());

        given().when().get(DEPLOYMENTS + "/linked" + API).then().statusCode(200)
            .body("properties.outputs.name.value", equalTo("linkedmain01"))
            .body("properties.parametersLink.uri", equalTo(parameters));
        given().when().get(RG + "/providers/Microsoft.Storage/storageAccounts/linkedmain01?api-version=2023-01-01")
            .then().statusCode(200);
        given().when().get(RG + "/providers/Microsoft.Storage/storageAccounts/linkedchild01?api-version=2023-01-01")
            .then().statusCode(200);
        given().when().get(DEPLOYMENTS + "/child" + API).then().statusCode(200)
            .body("properties.templateLink.uri", equalTo(template.replace("main.json", "children/child.json")));
        given().when().post(DEPLOYMENTS + "/linked/exportTemplate" + API).then().statusCode(200)
            .body("template.outputs.name.type", equalTo("string"));
    }

    @Test
    void aLinkThatCannotBeUsedIsInvalidContentLink() {
        String template = staged("versioned.json", "{\"contentVersion\": \"1.0.0.0\", \"resources\": []}");
        String missing = "http://localhost:" + RestAssured.port + "/devstoreaccount1/templates/missing.json";
        json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"uri\": \"" + missing + "\"}}}")
            .when().put(DEPLOYMENTS + "/broken" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidContentLink"))
            .body("error.message", startsWith("Unable to download deployment content from '" + missing + "'"));
        json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"uri\": \"" + template
            + "\", \"contentVersion\": \"2.0.0.0\"}}}")
            .when().post(DEPLOYMENTS + "/versioned/validate" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidContentLink"));
        json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"uri\": \"" + template
            + "\"}, \"parameters\": {}, \"parametersLink\": {\"uri\": \"" + template + "\"}}}")
            .when().put(DEPLOYMENTS + "/both" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidTemplate"));
        json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"id\": \"/subscriptions/x/"
            + "resourceGroups/y/providers/Microsoft.Resources/templateSpecs/z/versions/1\"}}}")
            .when().put(DEPLOYMENTS + "/spec" + API).then().statusCode(400)
            .body("error.message", containsString("template spec"));
        json("{\"properties\": {\"mode\": \"Incremental\", \"templateLink\": {\"uri\": \"http:/no-host.json\"}}}")
            .when().put(DEPLOYMENTS + "/nohost" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidContentLink"));
    }

    /** The documented contoso.uniqueName template, with an outer-scope nested deployment calling it too. */
    private static final String USER_FUNCTION_DEPLOYMENT = """
        {"properties": {"mode": "Incremental", "template": {
          "contentVersion": "1.0.0.0",
          "parameters": {"storageNamePrefix": {"type": "string", "maxLength": 11}},
          "functions": [{"namespace": "contoso", "members": {"uniqueName": {
            "parameters": [{"name": "namePrefix", "type": "string"}],
            "output": {"type": "string",
                       "value": "[format('{0}{1}', toLower(parameters('namePrefix')), uniqueString(resourceGroup().id))]"}
          }}}],
          "resources": [
            {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
             "name": "[contoso.uniqueName(parameters('storageNamePrefix'))]", "location": "westeurope",
             "kind": "StorageV2", "sku": {"name": "Standard_LRS"}},
            {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "outer-module",
             "properties": {"mode": "Incremental", "template": {
               "resources": [{"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                 "name": "[contoso.uniqueName('Outer')]", "location": "westeurope", "kind": "StorageV2",
                 "sku": {"name": "Standard_LRS"}}]}}}],
          "outputs": {"accountName": {"type": "string",
                                      "value": "[contoso.uniqueName(parameters('storageNamePrefix'))]"},
                      "outerName": {"type": "string", "value": "[contoso.uniqueName('Outer')]"}}},
          "parameters": {"storageNamePrefix": {"value": "Udf"}}}}
        """;

    @Test
    void userDefinedFunctionsNameResourcesAndOutputsAndReachAnOuterNestedDeployment() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("udf", USER_FUNCTION_DEPLOYMENT)));

        String accountName = given().when().get(DEPLOYMENTS + "/udf" + API).then().statusCode(200)
            .extract().path("properties.outputs.accountName.value");
        String outerName = given().when().get(DEPLOYMENTS + "/udf" + API)
            .then().extract().path("properties.outputs.outerName.value");
        assertTrue(accountName.startsWith("udf") && accountName.length() == 16, accountName);
        assertEquals(accountName.substring(3), outerName.substring(5), "the same uniqueString(resourceGroup().id)");
        given().when().get(RG + "/providers/Microsoft.Storage/storageAccounts/" + accountName + "?api-version=2023-01-01")
            .then().statusCode(200);
        given().when().get(RG + "/providers/Microsoft.Storage/storageAccounts/" + outerName + "?api-version=2023-01-01")
            .then().statusCode(200);
    }

    @Test
    void aUserDefinedFunctionReadingVariablesIsRefusedAtValidation() {
        json(USER_FUNCTION_DEPLOYMENT.replace("toLower(parameters('namePrefix'))", "variables('x')"))
            .when().post(DEPLOYMENTS + "/udf-bad/validate" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidTemplate"))
            .body("error.message", containsString("can't access variables"));
    }

    /** What Bicep 0.30 and later emit for {@code func prefix(env string) string => prefixByEnv[env]}. */
    private static final String FUNCTION_READING_VARIABLES_DEPLOYMENT = """
        {"properties": {"mode": "Incremental", "template": {
          "languageVersion": "2.0",
          "variables": {"prefixByEnv": {"dev": "contoso-dev"}},
          "functions": [{"namespace": "__bicep", "members": {"prefix": {
            "parameters": [{"type": "string", "name": "env"}],
            "output": {"type": "string", "value": "[variables('prefixByEnv')[parameters('env')]]"}}}}],
          "resources": {},
          "outputs": {"name": {"type": "string", "value": "[__bicep.prefix('dev')]"}}}}}
        """;

    @Test
    void aUserDefinedFunctionReadsTheTemplatesVariablesInALanguageVersion2Template() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("udf-vars", FUNCTION_READING_VARIABLES_DEPLOYMENT)),
            () -> given().when().get(DEPLOYMENTS + "/udf-vars" + API).asString());

        given().when().get(DEPLOYMENTS + "/udf-vars" + API).then().statusCode(200)
            .body("properties.outputs.name.value", equalTo("contoso-dev"));
    }

    private static final String TENANT_DEPLOYMENTS = "/providers/Microsoft.Resources/deployments";

    /** A tenant template that creates a resource group in a subscription through a nested deployment. */
    private static final String TENANT_DEPLOYMENT = """
        {"location": "westeurope", "properties": {"mode": "Incremental",
          "parameters": {"subscriptionId": {"value": "SUBSCRIPTION"}}, "template": {
          "parameters": {"subscriptionId": {"type": "string"}},
          "resources": [
            {"type": "Microsoft.Resources/deployments", "apiVersion": "2025-04-01", "name": "into-sub",
             "location": "westeurope", "subscriptionId": "[parameters('subscriptionId')]",
             "properties": {"mode": "Incremental", "expressionEvaluationOptions": {"scope": "inner"}, "template": {
               "resources": [{"type": "Microsoft.Resources/resourceGroups", "apiVersion": "2021-04-01",
                              "name": "rg-from-tenant", "location": "northeurope"}]}}}],
          "outputs": {
            "tenantId": {"type": "string", "value": "[tenant().tenantId]"},
            "groupId": {"type": "string",
                        "value": "[resourceId('Microsoft.Management/managementGroups', 'mg1')]"}}}}}
        """;

    private static String tenantDeployment() {
        return TENANT_DEPLOYMENT.replace("SUBSCRIPTION", SUB);
    }

    @Test
    void aTenantDeploymentRunsANestedDeploymentIntoASubscription() throws Exception {
        Response accepted = json(tenantDeployment()).when().put(TENANT_DEPLOYMENTS + "/tenant1" + API);
        accepted.then().statusCode(201)
            .body("id", equalTo(TENANT_DEPLOYMENTS + "/tenant1"))
            .body("location", equalTo("westeurope"));
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(TENANT_DEPLOYMENTS + "/tenant1" + API).asString());

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-from-tenant?api-version=2021-04-01")
            .then().statusCode(200).body("location", equalTo("northeurope"));
        given().when().get(TENANT_DEPLOYMENTS + "/tenant1" + API).then().statusCode(200)
            .body("properties.outputs.tenantId.value", not(emptyOrNullString()))
            .body("properties.outputs.groupId.value", equalTo("/providers/Microsoft.Management/managementGroups/mg1"));
        given().when().get(TENANT_DEPLOYMENTS + API).then().statusCode(200).body("value.name", contains("tenant1"));
        given().when().get(TENANT_DEPLOYMENTS + "/tenant1/operations" + API).then().statusCode(200)
            .body("value[0].properties.targetResource.resourceType", equalTo("Microsoft.Resources/deployments"));
        given().when().get(SUB_DEPLOYMENTS + API).then().statusCode(200)
            .body("value.name", not(hasItem("tenant1")));
        given().when().head(TENANT_DEPLOYMENTS + "/tenant1" + API).then().statusCode(204);
    }

    @Test
    void aTenantDeploymentNeedsALocationAndRefusesWhatATenantCannotHold() {
        json(tenantDeployment().replace("{\"location\": \"westeurope\", ", "{"))
            .when().post(TENANT_DEPLOYMENTS + "/t-noloc/validate" + API).then().statusCode(400)
            .body("error.code", equalTo("LocationRequired"))
            .body("error.message", containsString("tenant-scope deployment"));
        for (String template : List.of(
                "{\"resources\": [{\"type\": \"Microsoft.Resources/deployments\", \"apiVersion\": \"2025-04-01\","
                    + " \"name\": \"[subscription().subscriptionId]\", \"location\": \"westeurope\","
                    + " \"properties\": {\"mode\": \"Incremental\", \"template\": {}}}]}",
                "{\"resources\": [{\"type\": \"Microsoft.Storage/storageAccounts\", \"apiVersion\": \"2023-01-01\","
                    + " \"name\": \"sa\", \"location\": \"westeurope\"}]}",
                "{\"resources\": [{\"type\": \"Microsoft.Resources/resourceGroups\", \"apiVersion\": \"2021-04-01\","
                    + " \"name\": \"rg\", \"location\": \"westeurope\"}]}",
                "{\"resources\": [{\"type\": \"Microsoft.Resources/deployments\", \"apiVersion\": \"2025-04-01\","
                    + " \"name\": \"n\", \"resourceGroup\": \"rg\", \"properties\": {\"mode\": \"Incremental\","
                    + " \"template\": {}}}]}")) {
            json("{\"location\": \"westeurope\", \"properties\": {\"mode\": \"Incremental\", \"template\": "
                    + template + "}}")
                .when().post(TENANT_DEPLOYMENTS + "/t-bad/validate" + API).then().statusCode(400)
                .body("error.code", equalTo("InvalidTemplate"));
        }
    }

    @Test
    void resourceIdWithoutAGroupTakesTheSubscriptionLevelAtSubscriptionScope() throws Exception {
        String body = "{\"location\": \"westeurope\", \"properties\": {\"mode\": \"Incremental\", \"template\": "
            + "{\"resources\": [], \"outputs\": {\"id\": {\"type\": \"string\", "
            + "\"value\": \"[resourceId('Microsoft.Authorization/policyDefinitions', 'p')]\"}}}}}";
        assertEquals("Succeeded", awaitTerminal(json(body).when().put(SUB_DEPLOYMENTS + "/rid" + API)));
        given().when().get(SUB_DEPLOYMENTS + "/rid" + API).then().statusCode(200)
            .body("properties.outputs.id.value",
                equalTo("/subscriptions/" + SUB + "/providers/Microsoft.Authorization/policyDefinitions/p"));
    }

    @Test
    void aMissingResourceGroupIsResourceGroupNotFound() {
        json(DEPLOYMENT).when()
            .put("/subscriptions/" + SUB + "/resourceGroups/no-such-rg/providers/Microsoft.Resources/deployments/d"
                + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceGroupNotFound"));
    }

    @Test
    void aRunThatFailsUnexpectedlyLeavesItsRecordFailedAndReplaceable() throws Exception {
        String overflowing = """
            {"properties": {"mode": "Incremental", "template": {
              "outputs": {"big": {"type": "int", "value": "[add(9223372036854775807, 1)]"}}}}}
            """;
        assertEquals("Failed", awaitTerminal(put("overflow", overflowing)));

        given().when().get(DEPLOYMENTS + "/overflow" + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Failed"))
            .body("properties.error.code", equalTo("InternalServerError"));
        assertEquals("Failed", awaitTerminal(put("overflow", overflowing)), "a failed name can be deployed again");
        given().when().delete(DEPLOYMENTS + "/overflow" + API).then().statusCode(204);
    }

    @Test
    void laterPagesKeepTheFilterOfTheFirst() throws Exception {
        String failing = """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "BAD_NAME!",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}]}}}
            """;
        String empty = "{\"properties\": {\"mode\": \"Incremental\", \"template\": {\"resources\": []}}}";
        assertEquals("Succeeded", awaitTerminal(put("a", empty)));
        assertEquals("Failed", awaitTerminal(put("b", failing)));
        assertEquals("Succeeded", awaitTerminal(put("c", empty)));

        Response first = given().queryParam("$filter", "provisioningState eq 'Succeeded'").queryParam("$top", 1)
            .when().get(DEPLOYMENTS + API);
        first.then().statusCode(200).body("value.name", contains("a"));
        URI next = URI.create(first.path("nextLink"));
        given().urlEncodingEnabled(false).when().get(next.getRawPath() + "?" + next.getRawQuery())
            .then().statusCode(200)
            .body("value.name", contains("c"))
            .body("nextLink", nullValue());
    }

    @Test
    void deletingTheGroupDeletesItsDeploymentHistory() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("history",
            "{\"properties\": {\"mode\": \"Incremental\", \"template\": {\"resources\": []}}}")));

        int deleted = given().when().delete(RG + "?api-version=2021-04-01").then().extract().statusCode();
        assertTrue(deleted == 200 || deleted == 202, "the group delete answers " + deleted);
        json("{\"location\":\"westeurope\"}").when().put(RG + "?api-version=2021-04-01").then().statusCode(201);

        given().when().get(DEPLOYMENTS + "/history" + API).then().statusCode(404)
            .body("error.code", equalTo("DeploymentNotFound"));
        given().when().get(DEPLOYMENTS + API).then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void anExtensionResourceIsCreatedAtTheResourceItsScopeNames() throws Exception {
        String assignment = ACCOUNT + "/providers/Microsoft.Authorization/policyAssignments/onAccount";
        assertEquals("Succeeded", awaitTerminal(put("extension", """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "deploysa0001",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}},
              {"type": "Microsoft.Authorization/policyAssignments", "apiVersion": "2025-03-01", "name": "onAccount",
               "scope": "Microsoft.Storage/storageAccounts/deploysa0001", "dependsOn": ["deploysa0001"],
               "properties": {"policyDefinitionId":
                 "/providers/Microsoft.Authorization/policyDefinitions/0a914e76-4921-4c19-b460-a2d36003525a"}}]}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/extension" + API).asString());

        given().when().get(assignment + "?api-version=2025-03-01").then().statusCode(200)
            .body("properties.scope", equalTo(ACCOUNT));
        given().when().get(RG + "/providers/Microsoft.Authorization/policyAssignments/onAccount?api-version=2025-03-01")
            .then().statusCode(404);
    }

    @Test
    void anOuterNestedDeploymentKeepsTheParentsSecureValuesOutOfItsTemplate() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("withsecret", """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"value": "s3cr3t-value"}, "config": {"value": {"key": "0bj-s3cr3t"}}},
              "template": {
                "parameters": {"secret": {"type": "securestring"}, "config": {"type": "secureObject"},
                               "plain": {"type": "string", "defaultValue": "visible"}},
                "resources": [{"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01",
                  "name": "outerchild", "properties": {"mode": "Incremental", "template": {"resources": [],
                    "outputs": {"length": {"type": "int", "value": "[length(parameters('secret'))]"}}}}}]}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/withsecret" + API).asString());

        String exported = given().when().post(DEPLOYMENTS + "/outerchild/exportTemplate" + API).then()
            .statusCode(200).body("template.parameters.plain.defaultValue", equalTo("visible"))
            .extract().asString();
        assertFalse(exported.contains("s3cr3t"), exported);
        String child = given().when().get(DEPLOYMENTS + "/outerchild" + API).then().statusCode(200)
            .body("properties.outputs.length.value", equalTo(12))
            .extract().asString();
        assertFalse(child.contains("s3cr3t"), child);
    }

    @Test
    void aParameterWithANullReferenceIsAPlainValueAsAzdSendsIt() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("nullref", """
            {"properties": {"mode": "Incremental",
              "parameters": {"name": {"value": "plain", "reference": null}},
              "template": {"parameters": {"name": {"type": "string"}}, "resources": [],
                "outputs": {"name": {"type": "string", "value": "[parameters('name')]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/nullref" + API).asString());
        given().when().get(DEPLOYMENTS + "/nullref" + API).then().statusCode(200)
            .body("properties.outputs.name.value", equalTo("plain"));
    }

    @Test
    void aSymbolicTemplateDeploysInDependencyOrderAndReadsBySymbol() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("symbolic", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0", "contentVersion": "1.0.0.0",
              "definitions": {"accountName": {"type": "string", "minLength": 3}, "alias": {"$ref": "#/definitions/accountName"}},
              "parameters": {"account": {"$ref": "#/definitions/alias", "defaultValue": "deploysa0001"},
                             "note": {"type": "string", "nullable": true}},
              "resources": {
                "ids": {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                        "name": "[format('id{0}', copyIndex())]", "location": "westeurope",
                        "dependsOn": ["store"], "copy": {"name": "idcopy", "count": 2}},
                "after": {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                          "name": "after", "location": "westeurope", "dependsOn": ["ids"]},
                "store": {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                          "name": "[parameters('account')]", "location": "westeurope", "kind": "StorageV2",
                          "sku": {"name": "Standard_LRS"}},
                "mod": {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "symmodule",
                        "properties": {"mode": "Incremental", "template": {
                          "variables": {"answer": "from-inner"},
                          "resources": [],
                          "outputs": {"answer": {"type": "string", "value": "[variables('answer')]"}}}}}},
              "outputs": {
                "blob": {"$ref": "#/definitions/accountName", "value": "[reference('store').primaryEndpoints.blob]"},
                "second": {"type": "string", "value": "[reference('ids[1]', '2023-01-31', 'Full').name]"},
                "all": {"type": "int", "value": "[length(references('ids'))]"},
                "note": {"type": "bool", "value": "[equals(parameters('note'), null())]"},
                "inner": {"type": "string", "value": "[reference('mod').outputs.answer.value]"},
                "named": {"type": "string", "value": "[deployment().name]"},
                "hasNoMode": {"type": "bool", "value": "[empty(tryGet(deployment().properties, 'mode'))]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/symbolic" + API).asString());

        String blob = given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(200)
            .extract().path("properties.primaryEndpoints.blob");
        String identity = RG + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/";
        given().when().get(DEPLOYMENTS + "/symbolic" + API).then().statusCode(200)
            .body("properties.outputs.blob.value", equalTo(blob))
            .body("properties.outputs.blob.type", equalTo("string"))
            .body("properties.outputs.second.value", equalTo("id1"))
            .body("properties.outputs.all.value", equalTo(2))
            .body("properties.outputs.note.value", equalTo(true))
            .body("properties.outputs.inner.value", equalTo("from-inner"))
            .body("properties.outputs.named.value", equalTo("symbolic"))
            .body("properties.outputs.hasNoMode.value", equalTo(true))
            .body("properties.outputResources.id", contains(ACCOUNT, identity + "id0", identity + "id1",
                identity + "after"));
    }

    @Test
    void aReadOfAnEmptyCollectionAndANullableFunctionValueBothWork() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("emptyloop", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0",
              "definitions": {"maybeText": {"type": "string", "nullable": true}},
              "functions": [{"namespace": "floci", "members": {"echo": {
                "parameters": [{"name": "value", "$ref": "#/definitions/maybeText"}],
                "output": {"$ref": "#/definitions/maybeText", "value": "[parameters('value')]"}}}}],
              "resources": {
                "none": {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                         "name": "[format('none{0}', copyIndex())]", "location": "westeurope",
                         "copy": {"name": "nonecopy", "count": 0}},
                "reader": {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                           "name": "reader", "location": "westeurope",
                           "tags": {"count": "[string(length(references('none')))]"}}},
              "outputs": {"echoed": {"type": "bool", "value": "[equals(floci.echo(null()), null())]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/emptyloop" + API).asString());
        given().when().get(DEPLOYMENTS + "/emptyloop" + API).then().statusCode(200)
            .body("properties.outputs.echoed.value", equalTo(true));
        given().when().get(RG + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/reader?api-version=2023-01-31")
            .then().statusCode(200).body("tags.count", equalTo("0"));
    }

    @Test
    void anExistingResourceIsReadAndNeverDeployed() throws Exception {
        String missing = RG + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/neverdeployed";
        assertEquals("Succeeded", awaitTerminal(put("readexisting", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0",
              "resources": {
                "unread": {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                           "name": "neverdeployed", "existing": true},
                "store": {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                          "name": "deploysa0001", "location": "westeurope", "kind": "StorageV2",
                          "sku": {"name": "Standard_LRS"}}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/readexisting" + API).asString());

        given().when().get(missing + "?api-version=2023-01-31").then().statusCode(404);
        given().when().get(DEPLOYMENTS + "/readexisting" + API).then().statusCode(200)
            .body("properties.outputResources.id", contains(ACCOUNT));

        assertEquals("Succeeded", awaitTerminal(put("readexisting2", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0",
              "resources": {"store": {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                                      "name": "deploysa0001", "existing": true}},
              "outputs": {"kind": {"type": "string", "value": "[reference('store', '2023-01-01', 'Full').kind]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/readexisting2" + API).asString());
        given().when().get(DEPLOYMENTS + "/readexisting2" + API).then().statusCode(200)
            .body("properties.outputs.kind.value", equalTo("StorageV2"))
            .body("properties.outputResources", hasSize(0));
    }

    @Test
    void anExistingDeploymentIsReadForItsOutputsWithoutATemplate() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("producer", """
            {"properties": {"mode": "Incremental", "template": {"resources": [],
              "outputs": {"greeting": {"type": "string", "value": "hello"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/producer" + API).asString());

        assertEquals("Succeeded", awaitTerminal(put("consumer", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0",
              "resources": {"prior": {"type": "Microsoft.Resources/deployments", "apiVersion": "2025-04-01",
                                      "name": "producer", "existing": true}},
              "outputs": {"greeting": {"type": "string",
                                       "value": "[reference('prior').outputs.greeting.value]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/consumer" + API).asString());
        given().when().get(DEPLOYMENTS + "/consumer" + API).then().statusCode(200)
            .body("properties.outputs.greeting.value", equalTo("hello"))
            .body("properties.outputResources", hasSize(0));
    }

    @Test
    void aSymbolicTemplateNoLongerReadsAResourceByItsName() throws Exception {
        assertEquals("Failed", awaitTerminal(put("byname", """
            {"properties": {"mode": "Incremental", "template": {
              "languageVersion": "2.0",
              "resources": {"store": {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                                      "name": "deploysa0001", "location": "westeurope", "kind": "StorageV2",
                                      "sku": {"name": "Standard_LRS"}}},
              "outputs": {"blob": {"type": "object", "value": "[reference('deploysa0001')]"}}}}}
            """)));
        given().when().get(DEPLOYMENTS + "/byname" + API).then().statusCode(200)
            .body("properties.error.details[0].message", containsString("deploysa0001"));
    }

    @Test
    void nestedLambdasAreChargedToTheTemplatesExpansionBudget() throws Exception {
        assertEquals("Failed", awaitTerminal(put("lambdabudget", """
            {"properties": {"mode": "Incremental", "template": {"resources": [], "outputs": {"grid": {"type": "array",
              "value": "[map(range(0, 1000), lambda('i', map(range(0, 1000), lambda('j', lambdaVariables('j')))))]"}}}}}
            """)));
        given().when().get(DEPLOYMENTS + "/lambdabudget" + API).then().statusCode(200)
            .body("properties.error.details[0].message", containsString("lambda functions expand"));
    }

    @Test
    void deployerReadsTheCallersToken() throws Exception {
        String claims = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ("{\"oid\":\"11111111-2222-3333-4444-555555555555\",\"upn\":\"dev@floci.test\","
                + "\"tid\":\"99999999-0000-0000-0000-000000000009\"}").getBytes(StandardCharsets.UTF_8));
        Response accepted = given().contentType("application/json").header("Authorization", "Bearer e30." + claims + ".sig")
            .body("""
                {"properties": {"mode": "Incremental", "template": {"resources": [],
                  "functions": [{"namespace": "floci", "members": {"whoami": {"parameters": [],
                    "output": {"type": "string", "value": "[deployer().objectId]"}}}}],
                  "outputs": {
                  "who": {"type": "object", "value": "[deployer()]"},
                  "fromFunction": {"type": "string", "value": "[floci.whoami()]"},
                  "subnet": {"type": "string", "value": "[cidrSubnet('10.0.0.0/16', 24, 2)]"}}}}}
                """).when().put(DEPLOYMENTS + "/whoami" + API);
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(DEPLOYMENTS + "/whoami" + API).asString());

        given().when().get(DEPLOYMENTS + "/whoami" + API).then().statusCode(200)
            .body("properties.outputs.who.value.objectId", equalTo("11111111-2222-3333-4444-555555555555"))
            .body("properties.outputs.who.value.userPrincipalName", equalTo("dev@floci.test"))
            .body("properties.outputs.who.value.tenantId", equalTo("99999999-0000-0000-0000-000000000009"))
            .body("properties.outputs.fromFunction.value", equalTo("11111111-2222-3333-4444-555555555555"))
            .body("properties.outputs.subnet.value", equalTo("10.0.2.0/24"));
    }

    private static final String MANAGEMENT_GROUP = "/providers/Microsoft.Management/managementGroups/deploy-mg";
    private static final String MG_DEPLOYMENTS = MANAGEMENT_GROUP + "/providers/Microsoft.Resources/deployments";

    private static void managementGroupExists() {
        given().contentType("application/json").body("{}").when().put(MANAGEMENT_GROUP + "?api-version=2021-04-01")
            .then().statusCode(lessThan(300));
    }

    private static Response putAtManagementGroup(String name, String body) {
        return given().contentType("application/json").body(body).when().put(MG_DEPLOYMENTS + "/" + name + API);
    }

    @Test
    void aManagementGroupDeploymentCreatesItsResourcesAndReadsItsGroup() throws Exception {
        managementGroupExists();
        String policy = MANAGEMENT_GROUP + "/providers/Microsoft.Authorization/policyDefinitions/mgpolicy";
        Response accepted = putAtManagementGroup("mgdep", """
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {
              "resources": [{"type": "Microsoft.Authorization/policyDefinitions", "apiVersion": "2021-06-01",
                "name": "mgpolicy", "properties": {"mode": "All", "policyRule": {
                  "if": {"field": "type", "equals": "Microsoft.Storage/storageAccounts"},
                  "then": {"effect": "audit"}}}}],
              "outputs": {
                "group": {"type": "string", "value": "[managementGroup().name]"},
                "here": {"type": "string",
                  "value": "[managementGroupResourceId('Microsoft.Authorization/policyDefinitions', 'mgpolicy')]"},
                "there": {"type": "string",
                  "value": "[managementGroupResourceId('other', 'Microsoft.Authorization/policyDefinitions', 'x')]"},
                "level": {"type": "string", "value": "[resourceId('Microsoft.Authorization/policyDefinitions', 'x')]"}}}}}
            """);
        accepted.then().statusCode(201).body("id", equalTo(MG_DEPLOYMENTS + "/mgdep"));
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(MG_DEPLOYMENTS + "/mgdep" + API).asString());

        given().when().get(policy + "?api-version=2021-06-01").then().statusCode(200);
        given().when().get(MG_DEPLOYMENTS + "/mgdep" + API).then().statusCode(200)
            .body("location", equalTo("westeurope"))
            .body("properties.outputResources.id", contains(policy))
            .body("properties.outputs.group.value", equalTo("deploy-mg"))
            .body("properties.outputs.here.value", equalTo(policy))
            .body("properties.outputs.there.value", equalTo("/providers/Microsoft.Management/managementGroups/other"
                + "/providers/Microsoft.Authorization/policyDefinitions/x"))
            .body("properties.outputs.level.value", equalTo("/providers/Microsoft.Authorization/policyDefinitions/x"));
        given().when().get(MG_DEPLOYMENTS + API).then().statusCode(200).body("value.name", contains("mgdep"));
        given().when().get(MG_DEPLOYMENTS + "/mgdep/operations" + API).then().statusCode(200);
        given().when().head(MG_DEPLOYMENTS + "/mgdep" + API).then().statusCode(204);
        given().when().get("/providers/Microsoft.Resources/deployments/mgdep" + API).then().statusCode(404);
    }

    @Test
    void aNestedDeploymentReachesAManagementGroupAndASubscriptionFromIt() throws Exception {
        managementGroupExists();
        Response accepted = put("tomg", """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Resources/deployments", "apiVersion": "2025-04-01", "name": "intogroup",
               "scope": "Microsoft.Management/managementGroups/deploy-mg", "location": "westeurope",
               "properties": {"mode": "Incremental", "expressionEvaluationOptions": {"scope": "inner"}, "template": {
                 "resources": [
                   {"type": "Microsoft.Resources/deployments", "apiVersion": "2025-04-01", "name": "intosub",
                    "subscriptionId": "%s", "location": "westeurope",
                    "properties": {"mode": "Incremental", "template": {"resources": [
                      {"type": "Microsoft.Resources/resourceGroups", "apiVersion": "2021-04-01",
                       "name": "rg-from-mg", "location": "westeurope"}]}}}],
                 "outputs": {"group": {"type": "string", "value": "[managementGroup().name]"}}}}}]}}}
            """.formatted(SUB));
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(DEPLOYMENTS + "/tomg" + API).asString());

        given().when().get(MG_DEPLOYMENTS + "/intogroup" + API).then().statusCode(200)
            .body("properties.outputs.group.value", equalTo("deploy-mg"));
        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-from-mg?api-version=2021-04-01")
            .then().statusCode(200);
        given().when().get(DEPLOYMENTS + "/tomg" + API).then().statusCode(200)
            .body("properties.outputResources.id", contains("/subscriptions/" + SUB + "/resourceGroups/rg-from-mg"));
    }

    @Test
    void aManagementGroupDeploymentNeedsItsGroupALocationAndAResourceThatLivesThere() throws Exception {
        given().contentType("application/json").body("""
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {"resources": []}}}
            """).when().put("/providers/Microsoft.Management/managementGroups/no-such-mg/providers/"
                + "Microsoft.Resources/deployments/x" + API)
            .then().statusCode(404);
        managementGroupExists();
        putAtManagementGroup("noloc", """
            {"properties": {"mode": "Incremental", "template": {"resources": []}}}
            """).then().statusCode(400).body("error.code", equalTo("LocationRequired"));
        putAtManagementGroup("wronghome", """
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "deploysa0001",
               "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}}]}}}
            """).then().statusCode(400).body("error.code", equalTo("InvalidTemplate"));
        putAtManagementGroup("grouphome", """
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Resources/resourceGroups", "apiVersion": "2021-04-01", "name": "rg-not-here",
               "location": "westeurope"}]}}}
            """).then().statusCode(400).body("error.code", equalTo("InvalidTemplate"));
        given().when().get("/subscriptions/" + SUB + "/resourceGroups/rg-not-here?api-version=2021-04-01")
            .then().statusCode(404);
    }

    @Test
    void validateAtAManagementGroupEvaluatesAgainstItsGroup() {
        managementGroupExists();
        given().contentType("application/json").body("""
            {"location": "westeurope", "properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.Authorization/policyDefinitions", "apiVersion": "2021-06-01",
               "name": "[concat(managementGroup().name, '-policy')]", "properties": {"mode": "All", "policyRule": {
                 "if": {"field": "type", "equals": "Microsoft.Storage/storageAccounts"}, "then": {"effect": "audit"}}}}]}}}
            """).when().post(MG_DEPLOYMENTS + "/mgvalidate/validate" + API)
            .then().statusCode(200)
            .body("properties.validatedResources[0].id",
                equalTo(MANAGEMENT_GROUP + "/providers/Microsoft.Authorization/policyDefinitions/deploy-mg-policy"));
    }

    @Test
    void managementGroupIsAnErrorOutsideAManagementGroupDeployment() throws Exception {
        assertEquals("Failed", awaitTerminal(put("notmg", """
            {"properties": {"mode": "Incremental", "template": {"resources": [],
              "outputs": {"group": {"type": "string", "value": "[managementGroup().name]"}}}}}
            """)));
    }

    private static String vaultWithSecret(String name, boolean templateDeployment, String value) {
        String id = RG + "/providers/Microsoft.KeyVault/vaults/" + name;
        given().contentType("application/json").body("""
            {"location": "westeurope", "properties": {"tenantId": "00000000-0000-0000-0000-000000000000",
              "sku": {"family": "A", "name": "standard"}, "accessPolicies": [],
              "enabledForTemplateDeployment": %s}}
            """.formatted(templateDeployment)).when().put(id + "?api-version=2023-07-01").then().statusCode(lessThan(300));
        given().header("Authorization", "Bearer test").contentType("application/json")
            .body("{\"value\":\"" + value + "\"}")
            .when().put("/" + name + "-keyvault/secrets/app-secret").then().statusCode(200);
        return id;
    }

    @Test
    void aTemplateDeploysAVaultWithASecretTheDataPlaneServes() throws Exception {
        String vault = "kvsecret" + UUID.randomUUID().toString().substring(0, 8);

        assertEquals("Succeeded", awaitTerminal(put("kvsecret", """
            {"properties": {"mode": "Incremental",
              "parameters": {"password": {"value": "s3cr3t-value"}},
              "template": {
                "parameters": {"password": {"type": "securestring"}},
                "resources": [
                  {"type": "Microsoft.KeyVault/vaults/secrets", "apiVersion": "2024-11-01", "name": "%1$s/greeting",
                   "dependsOn": ["[resourceId('Microsoft.KeyVault/vaults', '%1$s')]"],
                   "properties": {"value": "[parameters('password')]"}},
                  {"type": "Microsoft.KeyVault/vaults", "apiVersion": "2024-11-01", "name": "%1$s",
                   "location": "westeurope",
                   "properties": {"tenantId": "00000000-0000-0000-0000-000000000000",
                                  "sku": {"family": "A", "name": "standard"}, "accessPolicies": []}}],
                "outputs": {"uri": {"type": "string",
                  "value": "[reference(resourceId('Microsoft.KeyVault/vaults/secrets', '%1$s', 'greeting')).secretUri]"}}}}}
            """.formatted(vault))), () -> given().when().get(DEPLOYMENTS + "/kvsecret" + API).asString());

        given().when().get(DEPLOYMENTS + "/kvsecret" + API).then().statusCode(200)
            .body("properties.outputs.uri.value", equalTo("https://" + vault + ".vault.azure.net/secrets/greeting"));
        given().header("Authorization", "Bearer test").when().get("/" + vault + "-keyvault/secrets/greeting")
            .then().statusCode(200).body("value", equalTo("s3cr3t-value"));
    }

    private static String referenceDeployment(String vaultId, String extra) {
        return """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"%s}}},
              "template": {"parameters": {"secret": {"type": "securestring"}}, "resources": [],
                "outputs": {"length": {"type": "int", "value": "[length(parameters('secret'))]"},
                            "startsWith": {"type": "string", "value": "[substring(parameters('secret'), 0, 3)]"}}}}}
            """.formatted(vaultId, extra);
    }

    @Test
    void aKeyVaultReferenceReadsTheSecretOfTheVaultItNamesAndNeverEchoesIt() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        vaultWithSecret("kvother" + suffix, true, "wrong-vault-value");
        String vault = vaultWithSecret("kvref" + suffix, true, "first-s3cr3t");
        String first = given().header("Authorization", "Bearer test")
            .when().get("/kvref" + suffix + "-keyvault/secrets/app-secret").then().statusCode(200)
            .extract().path("id");
        String pinned = first.substring(first.lastIndexOf('/') + 1);
        given().header("Authorization", "Bearer test").contentType("application/json")
            .body("{\"value\":\"later-s3cr3t!\"}")
            .when().put("/kvref" + suffix + "-keyvault/secrets/app-secret").then().statusCode(200);

        assertEquals("Succeeded", awaitTerminal(put("kvdep", referenceDeployment(vault, ""))),
            () -> given().when().get(DEPLOYMENTS + "/kvdep" + API).asString());
        String body = given().when().get(DEPLOYMENTS + "/kvdep" + API).then().statusCode(200)
            .body("properties.outputs.length.value", equalTo("later-s3cr3t!".length()))
            .body("properties.outputs.startsWith.value", equalTo("lat"))
            .extract().asString();
        assertFalse(body.contains("later-s3cr3t!"), body);

        assertEquals("Succeeded", awaitTerminal(put("kvpinned",
            referenceDeployment(vault, ", \"secretVersion\": \"" + pinned + "\""))));
        given().when().get(DEPLOYMENTS + "/kvpinned" + API).then().statusCode(200)
            .body("properties.outputs.startsWith.value", equalTo("fir"));

        String otherCasing = vault.substring(0, vault.lastIndexOf('/') + 1) + ("kvref" + suffix).toUpperCase();
        assertEquals("Succeeded", awaitTerminal(put("kvcasing", referenceDeployment(otherCasing, ""))));
        given().when().get(DEPLOYMENTS + "/kvcasing" + API).then().statusCode(200)
            .body("properties.outputs.startsWith.value", equalTo("lat"));
    }

    @Test
    void aKeyVaultReferenceFillsASecureObjectAndAConstraintErrorNeverShowsTheSecret() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String json = vaultWithSecret("kvjson" + suffix, true, "{\\\"region\\\":\\\"west\\\"}");
        assertEquals("Succeeded", awaitTerminal(put("kvobject", """
            {"properties": {"mode": "Incremental",
              "parameters": {"config": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
              "template": {"parameters": {"config": {"type": "secureObject"}}, "resources": [],
                "outputs": {"region": {"type": "string", "value": "[parameters('config').region]"}}}}}
            """.formatted(json))), () -> given().when().get(DEPLOYMENTS + "/kvobject" + API).asString());
        given().when().get(DEPLOYMENTS + "/kvobject" + API).then().statusCode(200)
            .body("properties.outputs.region.value", equalTo("west"));

        String leaky = vaultWithSecret("kvleak" + suffix, true, "leaky-s3cr3t");
        String answer = put("kvleak", """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
              "template": {"parameters": {"secret": {"type": "securestring", "allowedValues": ["other"]}},
                "resources": []}}}
            """.formatted(leaky)).then().statusCode(400).extract().asString();
        assertFalse(answer.contains("leaky-s3cr3t"), answer);
    }

    @Test
    void aFunctionThatFailsOnAKeyVaultSecretNeverQuotesIt() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String vault = vaultWithSecret("kvquote" + suffix, true, "not-a-number-s3cr3t");

        put("kvquotename", """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
              "template": {"parameters": {"secret": {"type": "securestring"}}, "resources": [
                {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                 "name": "[string(int(parameters('secret')))]", "location": "westeurope"}]}}}
            """.formatted(vault)).then().statusCode(400)
            .body("error.message", containsString("the value is not an integer"))
            .body("error.message", not(containsString("s3cr3t")));

        // Redaction knows only the secret's own text; a function must not quote a transformed copy either.
        for (String transformed : List.of("[string(int(toUpper(parameters('secret'))))]",
                "[cidrHost(substring(parameters('secret'), 4), 1)]", "[string(bool(skip(parameters('secret'), 1)))]",
                "[dateTimeAdd('2024-01-01', toUpper(parameters('secret')))]")) {
            String message = put("kvquotetransformed", """
                {"properties": {"mode": "Incremental",
                  "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
                  "template": {"parameters": {"secret": {"type": "securestring"}}, "resources": [
                    {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                     "name": "%s", "location": "westeurope"}]}}}
                """.formatted(vault, transformed)).then().statusCode(400).extract().path("error.message");
            assertThat(transformed, message.toLowerCase(Locale.ROOT), not(containsString("s3cr3t")));
        }

        assertEquals("Failed", awaitTerminal(put("kvquoteoutput", """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
              "template": {"parameters": {"secret": {"type": "securestring"}}, "resources": [],
                "outputs": {"number": {"type": "int", "value": "[int(parameters('secret'))]"}}}}}
            """.formatted(vault))));
        String deployment = given().when().get(DEPLOYMENTS + "/kvquoteoutput" + API).then().statusCode(200)
            .extract().asString();
        assertThat(deployment, containsString("is not an integer"));
        assertThat(deployment, not(containsString("s3cr3t")));
        String operations = given().when().get(DEPLOYMENTS + "/kvquoteoutput/operations" + API).then().statusCode(200)
            .extract().asString();
        assertThat(operations, not(containsString("s3cr3t")));

        String conditional = """
            {"properties": {"mode": "Incremental",
              "parameters": {"secret": {"reference": {"keyVault": {"id": "%s"}, "secretName": "app-secret"}}},
              "template": {"parameters": {"secret": {"type": "securestring"}}, "resources": [
                {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                 "name": "kvquoteid", "location": "westeurope",
                 "condition": "[equals(int(parameters('secret')), 1)]"}]}}}
            """.formatted(vault);
        assertEquals("Failed", awaitTerminal(put("kvquotecondition", conditional)));
        String failed = given().when().get(DEPLOYMENTS + "/kvquotecondition" + API).then().statusCode(200)
            .extract().asString();
        assertThat(failed, not(containsString("s3cr3t")));
        String predicted = given().contentType("application/json").body(conditional)
            .when().post(DEPLOYMENTS + "/kvquotecondition/whatIf" + API).asString();
        assertThat(predicted, not(containsString("s3cr3t")));
    }

    @Test
    void aKeyVaultReferenceNeedsAVaultThatAllowsTemplateDeploymentsASecretAndASecureParameter() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String closed = vaultWithSecret("kvclosed" + suffix, false, "hidden");
        put("kvclosed", referenceDeployment(closed, "")).then().statusCode(400)
            .body("error.code", equalTo("InvalidTemplate"))
            .body("error.message", containsString("enabledForTemplateDeployment"));
        String open = vaultWithSecret("kvopen" + suffix, true, "visible");
        put("kvnosecret", referenceDeployment(open, "").replace("app-secret", "no-such-secret")).then().statusCode(400)
            .body("error.message", containsString("no-such-secret"));
        put("kvnovault", referenceDeployment(RG + "/providers/Microsoft.KeyVault/vaults/absent" + suffix, ""))
            .then().statusCode(400).body("error.code", equalTo("InvalidTemplate"));
        put("kvplain", referenceDeployment(open, "").replace("securestring", "string")).then().statusCode(400)
            .body("error.message", containsString("securestring"));
    }

    @Test
    void aParentListsTheResourcesOfItsModulesAtAnyDepthAndNotTheModules() throws Exception {
        String identity = RG + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/";
        assertEquals("Succeeded", awaitTerminal(put("modules", """
            {"properties": {"mode": "Incremental", "template": {"resources": [
              {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
               "name": "toplevel", "location": "westeurope"},
              {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "module",
               "properties": {"mode": "Incremental", "template": {"resources": [
                 {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01", "name": "deploysa0001",
                  "location": "westeurope", "kind": "StorageV2", "sku": {"name": "Standard_LRS"}},
                 {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "submodule",
                  "properties": {"mode": "Incremental", "template": {"resources": [
                    {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                     "name": "nested", "location": "westeurope"}]}}}]}}}]}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/modules" + API).asString());

        given().when().get(DEPLOYMENTS + "/modules" + API).then().statusCode(200)
            .body("properties.outputResources.id", contains(identity + "toplevel", ACCOUNT, identity + "nested"))
            .body("properties.providers.namespace", contains("Microsoft.ManagedIdentity", "Microsoft.Storage"))
            .body("properties.providers.find { it.namespace == 'Microsoft.Storage' }.resourceTypes.resourceType",
                contains("storageAccounts"));
        given().when().get(DEPLOYMENTS + "/module" + API).then().statusCode(200)
            .body("properties.outputResources.id", contains(ACCOUNT, identity + "nested"));
    }

    @Test
    void azdsEmptySubscriptionTemplateRecordsTheVoidStateWithItsTags() throws Exception {
        Response accepted = given().contentType("application/json").body("""
            {"location": "westeurope",
             "tags": {"azd-env-name": "dev", "azd-deploy-reason": "down"},
             "properties": {"mode": "Incremental", "parameters": {}, "template": {
               "$schema": "https://schema.management.azure.com/schemas/2018-05-01/subscriptionDeploymentTemplate.json#",
               "contentVersion": "1.0.0.0", "parameters": {}, "variables": {}, "resources": [], "outputs": {}}}}
            """).when().put(SUB_DEPLOYMENTS + "/void" + API);
        accepted.then().statusCode(201);
        assertEquals("Succeeded", awaitTerminal(accepted),
            () -> given().when().get(SUB_DEPLOYMENTS + "/void" + API).asString());

        given().when().get(SUB_DEPLOYMENTS + "/void" + API).then().statusCode(200)
            .body("tags.azd-env-name", equalTo("dev"))
            .body("tags.azd-deploy-reason", equalTo("down"))
            .body("properties.outputResources", hasSize(0))
            .body("properties.providers", hasSize(0))
            .body("properties.timestamp", notNullValue());
    }

    @Test
    void anOuterNestedOutputReadsAResourceOnlyTheParentDeclares() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("outerref", """
            {"properties": {"mode": "Incremental", "template": {
              "variables": {"account": "deploysa0001"},
              "resources": [
                {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                 "name": "[variables('account')]", "location": "westeurope", "kind": "StorageV2",
                 "sku": {"name": "Standard_LRS"}},
                {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "outerreader",
                 "properties": {"mode": "Incremental", "template": {"resources": [], "outputs": {
                   "blob": {"type": "string",
                            "value": "[reference(variables('account')).primaryEndpoints.blob]"}}}}}],
              "outputs": {"blob": {"type": "string",
                                   "value": "[reference('outerreader').outputs.blob.value]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/outerreader" + API).asString());

        String blob = given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(200)
            .extract().path("properties.primaryEndpoints.blob");
        given().when().get(DEPLOYMENTS + "/outerref" + API).then().statusCode(200)
            .body("properties.outputs.blob.value", equalTo(blob));
    }

    @Test
    void anInnerGrandchildOfAnOuterChildReadsItsOwnResource() throws Exception {
        assertEquals("Succeeded", awaitTerminal(put("grandref", """
            {"properties": {"mode": "Incremental", "template": {
              "resources": [
                {"type": "Microsoft.ManagedIdentity/userAssignedIdentities", "apiVersion": "2023-01-31",
                 "name": "deploysa0001", "location": "westeurope"},
                {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "outerchild",
                 "properties": {"mode": "Incremental", "template": {"resources": [
                   {"type": "Microsoft.Resources/deployments", "apiVersion": "2022-09-01", "name": "innergrandchild",
                    "properties": {"mode": "Incremental", "expressionEvaluationOptions": {"scope": "inner"},
                     "template": {"resources": [
                       {"type": "Microsoft.Storage/storageAccounts", "apiVersion": "2023-01-01",
                        "name": "deploysa0001", "location": "westeurope", "kind": "StorageV2",
                        "sku": {"name": "Standard_LRS"}}],
                      "outputs": {"blob": {"type": "string",
                                           "value": "[reference('deploysa0001').primaryEndpoints.blob]"}}}}}],
                   "outputs": {"blob": {"type": "string",
                                        "value": "[reference('innergrandchild').outputs.blob.value]"}}}}}],
              "outputs": {"blob": {"type": "string",
                                   "value": "[reference('outerchild').outputs.blob.value]"}}}}}
            """)), () -> given().when().get(DEPLOYMENTS + "/innergrandchild" + API).asString());

        String blob = given().when().get(ACCOUNT + "?api-version=2023-01-01").then().statusCode(200)
            .extract().path("properties.primaryEndpoints.blob");
        given().when().get(DEPLOYMENTS + "/grandref" + API).then().statusCode(200)
            .body("properties.outputs.blob.value", equalTo(blob));
    }
}
