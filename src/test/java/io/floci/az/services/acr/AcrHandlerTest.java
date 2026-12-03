package io.floci.az.services.acr;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Management-plane coverage for Azure Container Registry in mocked mode (no Docker):
 * registry CRUD, listCredentials / regenerateCredential, and checkNameAvailability.
 *
 * <p>Always runs in mocked mode (no registry container) regardless of the default in application.yml.
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
public class AcrHandlerTest {

    private static final String SUB = "00000000-0000-0000-0000-000000000001";
    private static final String RG = "test-rg";
    private static final String API = "?api-version=2025-11-01";

    private String registries() {
        return "/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.ContainerRegistry/registries";
    }

    private String registry(String name) {
        return registries() + "/" + name;
    }

    @BeforeEach
    void reset() {
        given().when().post("/_floci/state/reset").then().statusCode(200);
    }

    private void createRegistry(String name) {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"},"
                        + "\"properties\":{\"adminUserEnabled\":true}}")
                .when().put(registry(name) + API)
                .then().statusCode(201);
    }

    @Test
    void createReturnsRegistryResource() {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"},"
                        + "\"properties\":{\"adminUserEnabled\":true}}")
                .when().put(registry("acrcreate") + API)
                .then().statusCode(201)
                .body("type", is("Microsoft.ContainerRegistry/registries"))
                .body("sku.name", is("Basic"))
                .body("properties.provisioningState", is("Succeeded"))
                .body("properties.adminUserEnabled", is(true))
                .body("properties.loginServer", is("acrcreate.azurecr.io"))
                // Fields the azurerm provider dereferences without nil checks — must be present.
                .body("properties.zoneRedundancy", is("Disabled"))
                .body("properties.publicNetworkAccess", is("Enabled"))
                // localPort reports the shared container's published port. Mocked mode starts no
                // container, so there is no port to report and the field is left out entirely.
                .body("properties", not(hasKey("localPort")));
    }

    @Test
    void publicNetworkAccessReadsBackWhatWasSetAndDefaultsToEnabled() {
        createRegistry("acrpnaopen");
        given().when().get(registry("acrpnaopen") + API)
                .then().statusCode(200)
                .body("properties.publicNetworkAccess", is("Enabled"));

        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Premium\"},"
                        + "\"properties\":{\"publicNetworkAccess\":\"Disabled\"}}")
                .when().put(registry("acrpnaclosed") + API)
                .then().statusCode(201)
                .body("properties.publicNetworkAccess", is("Disabled"));
        given().when().get(registry("acrpnaclosed") + API)
                .then().statusCode(200)
                .body("properties.publicNetworkAccess", is("Disabled"));

        given().contentType("application/json").body("{\"tags\":{\"env\":\"dev\"}}")
                .when().patch(registry("acrpnaclosed") + API)
                .then().statusCode(200)
                .body("properties.publicNetworkAccess", is("Disabled"));
        given().contentType("application/json")
                .body("{\"properties\":{\"publicNetworkAccess\":\"Enabled\"}}")
                .when().patch(registry("acrpnaclosed") + API)
                .then().statusCode(200)
                .body("properties.publicNetworkAccess", is("Enabled"));
    }

    @Test
    void roleAssignmentModeReadsBackWhatWasSetAndDefaultsToLegacy() {
        createRegistry("acrlegacy");
        given().when().get(registry("acrlegacy") + API)
                .then().statusCode(200)
                .body("properties.roleAssignmentMode", is("LegacyRegistryPermissions"));

        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"},"
                        + "\"properties\":{\"roleAssignmentMode\":\"AbacRepositoryPermissions\"}}")
                .when().put(registry("acrabac") + API)
                .then().statusCode(201)
                .body("properties.roleAssignmentMode", is("AbacRepositoryPermissions"));
        given().when().get(registry("acrabac") + API)
                .then().statusCode(200)
                .body("properties.roleAssignmentMode", is("AbacRepositoryPermissions"));

        given().contentType("application/json")
                .body("{\"properties\":{\"roleAssignmentMode\":\"LegacyRegistryPermissions\"}}")
                .when().patch(registry("acrabac") + API)
                .then().statusCode(200);
        given().contentType("application/json").body("{\"tags\":{\"env\":\"dev\"}}")
                .when().patch(registry("acrabac") + API)
                .then().statusCode(200)
                .body("properties.roleAssignmentMode", is("LegacyRegistryPermissions"));
    }

    @Test
    void getAndListReturnTheRegistry() {
        createRegistry("acrget");

        given().when().get(registry("acrget") + API)
                .then().statusCode(200).body("name", is("acrget"));

        given().when().get(registries() + API)
                .then().statusCode(200)
                .body("value.name", Matchers.hasItem("acrget"));
    }

    @Test
    void listCredentialsReturnsUsernameAndTwoPasswords() {
        createRegistry("acrcreds");

        given().when().post(registry("acrcreds") + "/listCredentials" + API)
                .then().statusCode(200)
                .body("username", is("acrcreds"))
                .body("passwords", hasSize(2))
                .body("passwords[0].name", is("password"))
                .body("passwords[0].value", notNullValue())
                .body("passwords[1].name", is("password2"));
    }

    @Test
    void regenerateCredentialRotatesThePrimaryPassword() {
        createRegistry("acrrotate");

        String before = given().when().post(registry("acrrotate") + "/listCredentials" + API)
                .then().statusCode(200).extract().jsonPath().getString("passwords[0].value");

        String after = given().contentType("application/json").body("{\"name\":\"password\"}")
                .when().post(registry("acrrotate") + "/regenerateCredential" + API)
                .then().statusCode(200).extract().jsonPath().getString("passwords[0].value");

        assertNotEquals(before, after);
    }

    @Test
    void checkNameAvailabilityReflectsExistingRegistries() {
        createRegistry("acrtaken");

        String checkPath = "/subscriptions/" + SUB
                + "/providers/Microsoft.ContainerRegistry/checkNameAvailability" + API;

        given().contentType("application/json")
                .body("{\"name\":\"acrtaken\",\"type\":\"Microsoft.ContainerRegistry/registries\"}")
                .when().post(checkPath)
                .then().statusCode(200)
                .body("nameAvailable", is(false))
                .body("reason", is("AlreadyExists"));

        given().contentType("application/json")
                .body("{\"name\":\"acrfreexyz\",\"type\":\"Microsoft.ContainerRegistry/registries\"}")
                .when().post(checkPath)
                .then().statusCode(200)
                .body("nameAvailable", is(true));
    }

    @Test
    void replicationsReturnsEmptyList() {
        createRegistry("acrrepl");
        // The azurerm provider lists geo-replications during Read; must be 200 + empty, not 404.
        given().when().get(registry("acrrepl") + "/replications" + API)
                .then().statusCode(200)
                .body("value", hasSize(0));
    }

    @Test
    void loginServerIsTheAzureHostnameForTheRegistry() {
        assertEquals("myregistry.azurecr.io", AcrHandler.loginServer("myregistry"));
        // Azure lowercases the login server even when the resource name is mixed case.
        assertEquals("myregistry.azurecr.io", AcrHandler.loginServer("MyRegistry"));
    }

    @Test
    void theRegistryIsResolvedFromTheRequestHost() {
        assertEquals("myregistry", AcrHandler.registryFromHost("myregistry.azurecr.io"));
        assertEquals("myregistry", AcrHandler.registryFromHost("MyRegistry.AzureCr.Io"));
        assertNull(AcrHandler.registryFromHost("localhost"));
        assertNull(AcrHandler.registryFromHost(".azurecr.io"));
        assertNull(AcrHandler.registryFromHost(null));
    }

    @Test
    void deleteRemovesTheRegistry() {
        createRegistry("acrdelete");

        given().when().delete(registry("acrdelete") + API).then().statusCode(202);
        given().when().get(registry("acrdelete") + API).then().statusCode(404);
    }

    @Test
    void registryAppearsInResourceIndexes() {
        createRegistry("acridx");

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG
                        + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'acridx' }.type",
                        is("Microsoft.ContainerRegistry/registries"));

        given().when().get("/subscriptions/" + SUB + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'acridx' }.type", is("Microsoft.ContainerRegistry/registries"));
    }

    @Test
    void typeAndResourceGroupSegmentsMatchInAnyCase() {
        String lowered = "/subscriptions/" + SUB + "/resourcegroups/" + RG + "/providers/Microsoft.ContainerRegistry";
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"}}")
                .when().put(lowered + "/REGISTRIES/acrlower" + API)
                .then().statusCode(201)
                .body("name", is("acrlower"))
                .body("type", is("Microsoft.ContainerRegistry/registries"));
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"}}")
                .when().put("/subscriptions/" + SUB + "/resourceGroups/other-rg/providers/Microsoft.ContainerRegistry"
                        + "/registries/acrother" + API)
                .then().statusCode(201);

        given().when().get(registry("acrlower") + API)
                .then().statusCode(200)
                .body("name", is("acrlower"));
        given().when().get(lowered + "/registries" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", is("acrlower"));
    }
}
