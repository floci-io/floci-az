package io.floci.az.services.vm;

import io.floci.az.core.StoredObject;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Quarkus-level tests for {@link VmHandler}, exercising the Microsoft.Compute/virtualMachines
 * ARM surface in mocked mode (no Docker).
 */
@QuarkusTest
@DisplayName("VmHandler — lifecycle and power state (mocked mode)")
@SuppressWarnings("unused")
class VmHandlerTest {

    private static final String SUB  = "test-sub-vm";
    private static final String RG   = "test-rg-vm";
    private static final String API  = "?api-version=2024-11-01";
    private static final String BASE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.Compute";

    private static final String CREATE_BODY = """
            {
              "location": "eastus",
              "tags": {"env": "test"},
              "properties": {
                "hardwareProfile": {"vmSize": "Standard_D2s_v3"},
                "storageProfile": {
                  "imageReference": {
                    "publisher": "Canonical",
                    "offer": "0001-com-ubuntu-server-jammy",
                    "sku": "22_04-lts",
                    "version": "latest"
                  },
                  "osDisk": {"createOption": "FromImage", "name": "myOsDisk"}
                },
                "osProfile": {"adminUsername": "azureuser", "computerName": "myvm"},
                "networkProfile": {
                  "networkInterfaces": [
                    {"id": "/subscriptions/test-sub-vm/resourceGroups/test-rg-vm/providers/Microsoft.Network/networkInterfaces/myvm-nic"}
                  ]
                }
              }
            }
            """;

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private void createVm(String vmName) {
        given().contentType("application/json").body(CREATE_BODY)
                .when().put(BASE + "/virtualMachines/" + vmName + API)
                .then().statusCode(201);
    }

    @Test
    void userAssignedIdentityUsesStoredIdsAndCanBeRemoved() {
        String identity = BASE.replace("Microsoft.Compute", "Microsoft.ManagedIdentity/userAssignedIdentities/lab");
        Response created = given().contentType("application/json").body(Map.of("location", "eastus"))
                .put(identity + "?api-version=2023-01-31").then().statusCode(201).extract().response();
        String vm = BASE + "/virtualMachines/withidentity" + API;
        given().contentType("application/json").body(Map.of("location", "eastus", "identity",
                Map.of("type", "UserAssigned", "userAssignedIdentities", Map.of(identity, Map.of("clientId", "ignored")))))
                .put(vm).then().statusCode(201);
        Map<String, Map<String, String>> assignments = given().get(vm).then().statusCode(200)
                .extract().path("identity.userAssignedIdentities");
        org.junit.jupiter.api.Assertions.assertEquals(created.getBody().jsonPath().getString("properties.clientId"),
                assignments.get(identity).get("clientId"));
        org.junit.jupiter.api.Assertions.assertEquals(created.getBody().jsonPath().getString("properties.principalId"),
                assignments.get(identity).get("principalId"));
        given().contentType("application/json").body(Map.of("identity", Map.of("type", "None")))
                .put(vm).then().statusCode(200);
        given().get(vm).then().statusCode(200).body("identity", nullValue());
    }

    @Test
    @DisplayName("GET unknown VM returns 404 ResourceNotFound")
    void getUnknownVmReturns404() {
        given().when().get(BASE + "/virtualMachines/no-such-vm" + API)
                .then().statusCode(404)
                .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    @DisplayName("PUT creates VM (201) with Succeeded state and echoed properties")
    void createVmReturns201() {
        given().contentType("application/json").body(CREATE_BODY)
                .when().put(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(201)
                .body("name", equalTo("vm1"))
                .body("type", equalTo("Microsoft.Compute/virtualMachines"))
                .body("location", equalTo("eastus"))
                .body("tags.env", equalTo("test"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.vmId", not(emptyOrNullString()))
                .body("properties.hardwareProfile.vmSize", equalTo("Standard_D2s_v3"))
                .body("properties.osProfile.adminUsername", equalTo("azureuser"));
    }

    @Test
    @DisplayName("PUT existing VM returns 200 (update)")
    void updateVmReturns200() {
        createVm("vm1");
        given().contentType("application/json").body(CREATE_BODY)
                .when().put(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(200);
    }

    @Test
    @DisplayName("PUT with an empty additionalCapabilities object: neither PUT nor GET returns it")
    void emptyAdditionalCapabilitiesIsNotEchoed() {
        // azurerm sends {} when the additional_capabilities block is absent; Azure returns no object,
        // and echoing {} makes the provider plan a block of false flags after every apply.
        String body = CREATE_BODY.replace("\"hardwareProfile\"", "\"additionalCapabilities\": {}, \"hardwareProfile\"");
        given().contentType("application/json").body(body)
                .when().put(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(201)
                .body("properties", not(hasKey("additionalCapabilities")));
        given().when().get(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(200)
                .body("properties", not(hasKey("additionalCapabilities")))
                .body("properties.hardwareProfile.vmSize", equalTo("Standard_D2s_v3"));
    }

    @Test
    @DisplayName("A VM stored with an empty additionalCapabilities object is served without it")
    void storedEmptyAdditionalCapabilitiesIsNotEchoed() throws Exception {
        // State written before PUT dropped the empty object must not keep the drift alive.
        VirtualMachine stored = new VirtualMachine();
        stored.setSubscriptionId(SUB);
        stored.setResourceGroup(RG);
        stored.setName("storedvm");
        stored.setLocation("eastus");
        stored.setProvisioningState("Succeeded");
        stored.setTimeCreated(Instant.now());
        stored.setVmId("00000000-0000-0000-0000-00000000c0de");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("additionalCapabilities", new LinkedHashMap<>());
        properties.put("hardwareProfile", Map.of("vmSize", "Standard_B1s"));
        stored.setProperties(properties);
        String key = (BASE + "/virtualMachines/storedvm").toLowerCase();
        storageFactory.<StoredObject>create("vm").put(key, new StoredObject(key,
                CoreJackson.jsonMapper().writeValueAsBytes(stored), Map.of(), Instant.now(), key));

        given().when().get(BASE + "/virtualMachines/storedvm" + API)
                .then().statusCode(200)
                .body("properties", not(hasKey("additionalCapabilities")))
                .body("properties.hardwareProfile.vmSize", equalTo("Standard_B1s"));
    }

    @Test
    @DisplayName("PUT with additionalCapabilities members set: GET returns exactly those members")
    void setAdditionalCapabilitiesIsEchoed() {
        String body = CREATE_BODY.replace("\"hardwareProfile\"",
                "\"additionalCapabilities\": {\"hibernationEnabled\": true}, \"hardwareProfile\"");
        given().contentType("application/json").body(body)
                .when().put(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(201);
        given().when().get(BASE + "/virtualMachines/vm1" + API)
                .then().statusCode(200)
                .body("properties.additionalCapabilities.hibernationEnabled", equalTo(true))
                .body("properties.additionalCapabilities", not(hasKey("ultraSSDEnabled")));
    }

    @Test
    @DisplayName("GET VM with $expand=instanceView includes power state running")
    void getWithInstanceViewExpand() {
        createVm("vm1");
        given().when().get(BASE + "/virtualMachines/vm1?api-version=2024-11-01&$expand=instanceView")
                .then().statusCode(200)
                .body("properties.instanceView.statuses.code", hasItem("PowerState/running"));
    }

    @Test
    @DisplayName("GET instanceView returns ProvisioningState and PowerState statuses")
    void instanceViewStatuses() {
        createVm("vm1");
        given().when().get(BASE + "/virtualMachines/vm1/instanceView" + API)
                .then().statusCode(200)
                .body("computerName", equalTo("myvm"))
                .body("statuses.code", hasItems("ProvisioningState/succeeded", "PowerState/running"));
    }

    @Test
    @DisplayName("powerOff -> stopped, start -> running, deallocate -> deallocated")
    void powerTransitions() {
        createVm("vm1");

        given().when().post(BASE + "/virtualMachines/vm1/powerOff" + API).then().statusCode(202);
        given().when().get(BASE + "/virtualMachines/vm1/instanceView" + API)
                .then().body("statuses.code", hasItem("PowerState/stopped"));

        given().when().post(BASE + "/virtualMachines/vm1/start" + API).then().statusCode(202);
        given().when().get(BASE + "/virtualMachines/vm1/instanceView" + API)
                .then().body("statuses.code", hasItem("PowerState/running"));

        given().when().post(BASE + "/virtualMachines/vm1/deallocate" + API).then().statusCode(202);
        given().when().get(BASE + "/virtualMachines/vm1/instanceView" + API)
                .then().body("statuses.code", hasItem("PowerState/deallocated"));
    }

    @Test
    @DisplayName("power action returns Azure-AsyncOperation header for SDK LRO polling")
    void powerActionEmitsAsyncHeader() {
        createVm("vm1");
        given().when().post(BASE + "/virtualMachines/vm1/restart" + API)
                .then().statusCode(202)
                .header("Azure-AsyncOperation", containsString("/operations/"));
    }

    @Test
    @DisplayName("Power action polling preserves HTTPS behind a TLS-terminating proxy")
    void powerActionPollingPreservesForwardedHttps() {
        createVm("vm1");
        Response response = given().header("X-Forwarded-Proto", "https")
                .when().post(BASE + "/virtualMachines/vm1/restart" + API);
        response.then().statusCode(202)
                .header("Azure-AsyncOperation", startsWith("https://"))
                .header("Location", equalTo(response.header("Azure-AsyncOperation") + "&monitor=true"));
    }

    @Test
    @DisplayName("List by resource group returns created VMs")
    void listByResourceGroup() {
        createVm("vm1");
        createVm("vm2");
        given().when().get(BASE + "/virtualMachines" + API)
                .then().statusCode(200)
                .body("value.name", hasItems("vm1", "vm2"));
    }

    @Test
    @DisplayName("DELETE removes the VM (then GET 404)")
    void deleteVm() {
        createVm("vm1");
        given().when().delete(BASE + "/virtualMachines/vm1" + API).then().statusCode(204);
        given().when().get(BASE + "/virtualMachines/vm1" + API).then().statusCode(404);
        // Deleting a non-existent VM is idempotent (204).
        given().when().delete(BASE + "/virtualMachines/vm1" + API).then().statusCode(204);
    }

    @Test
    @DisplayName("Network interface stub synthesizes a private IP and Succeeded state")
    void networkInterfaceStub() {
        String nicPath = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.Network/networkInterfaces/myvm-nic";
        given().contentType("application/json")
                .body("""
                    {"location":"eastus","properties":{"ipConfigurations":[
                      {"name":"ipconfig1","properties":{"subnet":{"id":"/subscriptions/x/.../subnets/default"}}}
                    ]}}
                    """)
                .when().put(nicPath + API)
                .then().statusCode(200)
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.ipConfigurations[0].properties.privateIPAddress", not(emptyOrNullString()));
    }

    @Test
    @DisplayName("VMs appear in the resource-group and subscription /resources indexes")
    void vmAppearsInResourceIndexes() {
        createVm("vm-idx");
        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG + "/resources" + API)
                .then().statusCode(200)
                .body("value.find { it.name == 'vm-idx' }.type",
                        equalTo("Microsoft.Compute/virtualMachines"));

        given().when().get("/subscriptions/" + SUB + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'vm-idx' }.type", equalTo("Microsoft.Compute/virtualMachines"));
    }

    @Test
    @DisplayName("Type and resourceGroups segments match in any case")
    void typeAndResourceGroupSegmentsMatchInAnyCase() {
        String lowered = "/subscriptions/" + SUB + "/resourcegroups/" + RG + "/providers/Microsoft.Compute";
        given().contentType("application/json").body(CREATE_BODY)
                .when().put(lowered + "/virtualmachines/vm-lower" + API)
                .then().statusCode(201)
                .body("name", equalTo("vm-lower"))
                .body("type", equalTo("Microsoft.Compute/virtualMachines"));
        given().contentType("application/json").body(CREATE_BODY)
                .when().put("/subscriptions/" + SUB + "/resourceGroups/other-rg/providers/Microsoft.Compute"
                        + "/virtualMachines/vm-other" + API)
                .then().statusCode(201);

        given().when().get(BASE + "/virtualMachines/vm-lower" + API)
                .then().statusCode(200)
                .body("name", equalTo("vm-lower"));
        given().when().get(lowered + "/virtualmachines" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("vm-lower"));
    }
}
