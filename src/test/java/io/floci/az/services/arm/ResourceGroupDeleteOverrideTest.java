package io.floci.az.services.arm;

import io.floci.az.services.iothub.IotHubTestClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * {@code parity-overrides.resource-group-delete} alone: {@code DELETE} is the long-running cascade and the
 * generic listings show what it deletes, while every PUT keeps its default answer.
 */
@QuarkusTest
@TestProfile(ResourceGroupDeleteOverrideTest.DeleteOnly.class)
@DisplayName("ARM resource groups: resource-group-delete override alone")
class ResourceGroupDeleteOverrideTest {

    public static class DeleteOnly implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.parity-overrides.resource-group-delete", "true");
        }
    }

    private static final String SUB = "7a1d0000-0000-4000-8000-00000000c0a4";
    private static final String API = "?api-version=2024-11-01";
    private static final String EVENT_GRID_API = "?api-version=2022-06-15";
    private static final String MONITOR_API = "?api-version=2022-10-01";
    private static final String EMAIL_API = "?api-version=2023-04-01";

    private static String group(String name) {
        return "/subscriptions/" + SUB + "/resourceGroups/" + name;
    }

    private static RequestSpecification json(String body) {
        return given().contentType("application/json").body(body);
    }

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    /** The cascade goes through each vault's own delete, so a vault in the group is soft-deleted, not lost. */
    @Test
    void theCascadeSoftDeletesAKeyVault() {
        String keyVaultApi = "?api-version=2023-02-01";
        json("{\"location\":\"eastus\"}").when().put(group("rg-kv") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{\"accessPolicies\":[]}}")
            .when().put(group("rg-kv") + "/providers/Microsoft.KeyVault/vaults/kv-cascade" + keyVaultApi)
            .then().statusCode(201);

        given().when().delete(group("rg-kv") + API).then().statusCode(202);

        given().when().get("/subscriptions/" + SUB
                + "/providers/Microsoft.KeyVault/locations/eastus/deletedVaults/kv-cascade" + keyVaultApi)
            .then().statusCode(200)
            .body("properties.vaultId", equalTo(group("rg-kv") + "/providers/Microsoft.KeyVault/vaults/kv-cascade"));
    }

    /** The cascade goes through each account's own delete, so an Azure OpenAI account is soft-deleted, not lost. */
    @Test
    void theCascadeSoftDeletesACognitiveServicesAccount() {
        String cognitiveApi = "?api-version=2026-03-01";
        json("{\"location\":\"eastus\"}").when().put(group("rg-aoai") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"kind\":\"OpenAI\",\"sku\":{\"name\":\"S0\"},"
                + "\"properties\":{\"customSubDomainName\":\"aoai-cascade\"}}")
            .when().put(group("rg-aoai") + "/providers/Microsoft.CognitiveServices/accounts/aoai-cascade" + cognitiveApi)
            .then().statusCode(201);

        given().when().delete(group("rg-aoai") + API).then().statusCode(202);

        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.CognitiveServices/locations/eastus"
                + "/resourceGroups/rg-aoai/deletedAccounts/aoai-cascade" + cognitiveApi)
            .then().statusCode(200)
            .body("properties.customSubDomainName", equalTo("aoai-cascade"));
    }

    /** Azure soft-deletes the workspaces and API Management services of a deleted group, so azd purges them after. */
    @Test
    void theCascadeSoftDeletesAWorkspaceAndAnApiManagementService() {
        String apimApi = "?api-version=2022-08-01";
        String workspace = group("rg-soft") + "/providers/Microsoft.OperationalInsights/workspaces/soft-ws";
        String apim = group("rg-soft") + "/providers/Microsoft.ApiManagement/service/soft-apim-cascade";
        json("{\"location\":\"eastus\"}").when().put(group("rg-soft") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{}}").when().put(workspace + MONITOR_API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"sku\":{\"name\":\"Consumption\",\"capacity\":0},"
                + "\"properties\":{\"publisherEmail\":\"a@example.com\",\"publisherName\":\"a\"}}")
            .when().put(apim + apimApi).then().statusCode(200);

        given().when().delete(group("rg-soft") + API).then().statusCode(202);

        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.OperationalInsights/deletedWorkspaces"
                + MONITOR_API)
            .then().statusCode(200)
            .body("value.id", hasItem(workspace));
        given().when().get("/subscriptions/" + SUB
                + "/providers/Microsoft.ApiManagement/locations/eastus/deletedservices/soft-apim-cascade" + apimApi)
            .then().statusCode(200)
            .body("properties.serviceId", equalTo(apim));
    }

    /**
     * A disk sorts before the VM that holds it and answers 409 while attached, so the cascade must come back to it
     * once the VM is gone. The generic listing shows the disk, which is outside the default one.
     */
    @Test
    void theCascadeDeletesAVmAndTheDiskAttachedToIt() {
        String diskApi = "?api-version=2023-04-02";
        String disk = group("rg-disk") + "/providers/Microsoft.Compute/disks/data1";
        String vm = group("rg-disk") + "/providers/Microsoft.Compute/virtualMachines/vm1";
        json("{\"location\":\"eastus\"}").when().put(group("rg-disk") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{\"creationData\":{\"createOption\":\"Empty\"},"
                + "\"diskSizeGB\":4}}")
            .when().put(disk + diskApi).then().statusCode(200);
        json("{\"location\":\"eastus\",\"properties\":{\"storageProfile\":{\"dataDisks\":[{\"name\":\"data1\","
                + "\"lun\":0,\"createOption\":\"Attach\",\"managedDisk\":{\"id\":\"" + disk + "\"}}]}}}")
            .when().put(vm + "?api-version=2024-03-01").then().statusCode(201);
        given().when().get(group("rg-disk") + "/resources" + API)
            .then().statusCode(200).body("value.id", hasItem(disk));

        given().when().delete(group("rg-disk") + API).then().statusCode(202);

        given().when().get(vm + "?api-version=2024-03-01").then().statusCode(404);
        given().when().get(disk + diskApi).then().statusCode(404);
    }

    @Test
    void theCascadeDeletesASqlVirtualMachineAndItsVm() {
        String vm = group("rg-sqlvm") + "/providers/Microsoft.Compute/virtualMachines/sql1";
        String sqlVm = group("rg-sqlvm") + "/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/sql1";
        json("{\"location\":\"eastus\"}").when().put(group("rg-sqlvm") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{}}").when().put(vm + "?api-version=2024-03-01")
            .then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{\"virtualMachineResourceId\":\"" + vm + "\","
                + "\"sqlServerLicenseType\":\"PAYG\"}}").when().put(sqlVm + "?api-version=2023-10-01")
            .then().statusCode(201);
        given().when().get(group("rg-sqlvm") + "/resources" + API)
            .then().statusCode(200).body("value.id", hasItems(vm, sqlVm));

        given().when().delete(group("rg-sqlvm") + API).then().statusCode(202);

        given().when().get(vm + "?api-version=2024-03-01").then().statusCode(404);
        given().when().get(sqlVm + "?api-version=2023-10-01").then().statusCode(404);
    }

    /**
     * A set a disk names refuses its delete until the disk is gone, so the cascade comes back to it after the disk and
     * deletes both, whichever it reached first.
     */
    @Test
    void theCascadeDeletesADiskEncryptionSetAndTheDiskThatNamesIt() {
        String set = group("rg-des") + "/providers/Microsoft.Compute/diskEncryptionSets/des1";
        String disk = group("rg-des") + "/providers/Microsoft.Compute/disks/data1";
        json("{\"location\":\"eastus\"}").when().put(group("rg-des") + API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"},\"properties\":{\"activeKey\":"
                + "{\"keyUrl\":\"https://kv1.vault.azure.net/keys/k/0123456789abcdef0123456789abcdef\"}}}")
            .when().put(set + "?api-version=2022-03-02").then().statusCode(200);
        json("{\"location\":\"eastus\",\"properties\":{\"creationData\":{\"createOption\":\"Empty\"},"
                + "\"diskSizeGB\":4,\"encryption\":{\"diskEncryptionSetId\":\"" + set + "\"}}}")
            .when().put(disk + "?api-version=2023-04-02").then().statusCode(200);
        given().when().get(group("rg-des") + "/resources" + API)
            .then().statusCode(200).body("value.id", hasItems(set, disk));

        given().when().delete(group("rg-des") + API).then().statusCode(202);

        given().when().get(set + "?api-version=2022-03-02").then().statusCode(404);
        given().when().get(disk + "?api-version=2023-04-02").then().statusCode(404);
    }

    /**
     * A disk a VM in another group holds stays in use however often the cascade comes back to it, so the group's
     * delete is blocked, as Azure blocks it: the group and the disk stay, and the poll answers 409.
     */
    @Test
    void aDiskAVmInAnotherGroupHoldsBlocksItsGroupsDelete() {
        String diskApi = "?api-version=2023-04-02";
        String disk = group("rg-held") + "/providers/Microsoft.Compute/disks/held";
        String vm = group("rg-holder") + "/providers/Microsoft.Compute/virtualMachines/vm1";
        String emptyDisk = "{\"location\":\"eastus\",\"properties\":{\"creationData\":{\"createOption\":\"Empty\"},"
            + "\"diskSizeGB\":4}}";
        json("{\"location\":\"eastus\"}").when().put(group("rg-held") + API).then().statusCode(201);
        json("{\"location\":\"eastus\"}").when().put(group("rg-holder") + API).then().statusCode(201);
        json(emptyDisk).when().put(disk + diskApi).then().statusCode(200);
        json(emptyDisk).when().put(group("rg-held") + "/providers/Microsoft.Compute/disks/free" + diskApi)
            .then().statusCode(200);
        json("{\"location\":\"eastus\",\"properties\":{\"storageProfile\":{\"dataDisks\":[{\"name\":\"held\","
                + "\"lun\":0,\"createOption\":\"Attach\",\"managedDisk\":{\"id\":\"" + disk + "\"}}]}}}")
            .when().put(vm + "?api-version=2024-03-01").then().statusCode(201);

        String poll = given().when().delete(group("rg-held") + API).then().statusCode(202)
            .extract().header("Location");
        URI pollUrl = URI.create(poll);
        given().when().get(pollUrl.getPath() + "?" + pollUrl.getRawQuery())
            .then().statusCode(409)
            .body("error.code", equalTo("ResourceGroupDeletionBlocked"))
            .body("error.message", startsWith("Deletion of resource group 'rg-held' failed as resources with "
                + "identifiers 'Microsoft.Compute/disks/held' could not be deleted. The provisioning state of the "
                + "resource group will be rolled back."))
            .body("error.details[0].target", equalTo(disk))
            .body("error.details[0].message", containsString("OperationNotAllowed"));

        given().when().get(group("rg-held") + API).then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"));
        given().when().get(disk + diskApi).then().statusCode(200).body("managedBy", equalTo(vm));
        given().when().get(group("rg-held") + "/providers/Microsoft.Compute/disks/free" + diskApi)
            .then().statusCode(404);
    }

    @Test
    void everyPutStays201() {
        json("{\"location\":\"eastus\"}").when().put(group("rg-del-only") + API).then().statusCode(201);
        json("{\"location\":\"eastus\"}").when().put(group("rg-del-only") + API).then().statusCode(201);
    }

    @Test
    void theListingsShowAndTheCascadeDeletesEventGridMonitorAndEmailResources() {
        json("{\"location\":\"eastus\"}").when().put(group("rg-idx") + API).then().statusCode(201);
        String topic = group("rg-idx") + "/providers/Microsoft.EventGrid/topics/idx-topic";
        String workspace = group("rg-idx") + "/providers/Microsoft.OperationalInsights/workspaces/idx-ws";
        String email = group("rg-idx") + "/providers/Microsoft.Communication/emailServices/idx-email";
        json("{\"location\":\"eastus\",\"properties\":{}}").when().put(topic + EVENT_GRID_API).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{}}").when().put(workspace + MONITOR_API).then().statusCode(201);
        json("{\"location\":\"global\",\"properties\":{\"dataLocation\":\"United States\"}}")
            .when().put(email + EMAIL_API).then().statusCode(201);

        given().when().get(group("rg-idx") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(topic))
            .body("value.id", hasItem(workspace))
            .body("value.id", hasItem(email))
            .body("value.find { it.id == '" + workspace + "' }.type",
                equalTo("Microsoft.OperationalInsights/workspaces"));

        given().when().delete(group("rg-idx") + API)
            .then().statusCode(202)
            .header("Location", notNullValue());

        given().when().get(topic + EVENT_GRID_API).then().statusCode(404);
        given().when().get(workspace + MONITOR_API).then().statusCode(404);
        given().when().get(email + EMAIL_API).then().statusCode(404);
    }

    /** A search service is listed with its group, deleted with it, and its global name is free again. */
    @Test
    void theCascadeDeletesASearchServiceAndFreesItsName() {
        String searchApi = "?api-version=2025-05-01";
        String body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"basic\"}}";
        json("{\"location\":\"eastus\"}").when().put(group("rg-search") + API).then().statusCode(201);
        String search = group("rg-search") + "/providers/Microsoft.Search/searchServices/idx-search";
        json(body).when().put(search + searchApi).then().statusCode(201);

        given().when().get(group("rg-search") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(search));

        given().when().delete(group("rg-search") + API).then().statusCode(202);

        given().when().get(search + searchApi).then().statusCode(404);
        json(body).when().put(group("rg-other") + "/providers/Microsoft.Search/searchServices/idx-search" + searchApi)
            .then().statusCode(201);
    }

    /** A Cosmos DB account is listed with its group and deleted with it, its data-plane databases too. */
    @Test
    void theCascadeDeletesACosmosAccountWithItsDataPlaneDatabases() {
        String cosmosApi = "?api-version=2024-05-15";
        json("{\"location\":\"eastus\"}").when().put(group("rg-cosmos") + API).then().statusCode(201);
        String account = group("rg-cosmos") + "/providers/Microsoft.DocumentDB/databaseAccounts/cascade-cosmos";
        json("{\"location\":\"eastus\",\"properties\":{\"databaseAccountOfferType\":\"Standard\"}}")
            .when().put(account + cosmosApi).then().statusCode(200);
        json("{\"properties\":{\"resource\":{\"id\":\"shop\"}}}")
            .when().put(account + "/sqlDatabases/shop" + cosmosApi).then().statusCode(200);
        given().when().get("/cascade-cosmos-cosmos/dbs/shop").then().statusCode(200);

        given().when().get(group("rg-cosmos") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(account));

        given().when().delete(group("rg-cosmos") + API).then().statusCode(202);

        given().when().get(account + cosmosApi).then().statusCode(404);
        given().when().get("/cascade-cosmos-cosmos/dbs/shop").then().statusCode(404);
    }

    /** A data factory is listed with its group and deleted with it, its runtimes too, and its name is free again. */
    @Test
    void theCascadeDeletesADataFactoryAndFreesItsName() {
        String adfApi = "?api-version=2018-06-01";
        String body = "{\"location\":\"eastus\"}";
        json(body).when().put(group("rg-adf") + API).then().statusCode(201);
        String factory = group("rg-adf") + "/providers/Microsoft.DataFactory/factories/cascade-adf";
        json(body).when().put(factory + adfApi).then().statusCode(200);
        json("{\"properties\":{\"type\":\"SelfHosted\"}}").when().put(factory + "/integrationRuntimes/ir1" + adfApi)
            .then().statusCode(200);

        given().when().get(group("rg-adf") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(factory));

        given().when().delete(group("rg-adf") + API).then().statusCode(202);

        given().when().get(factory + adfApi).then().statusCode(404);
        json(body).when().put(group("rg-other") + "/providers/Microsoft.DataFactory/factories/cascade-adf" + adfApi)
            .then().statusCode(200);
    }

    /** A Recovery Services vault is listed with its group and deleted with it, its policies too. */
    @Test
    void theCascadeDeletesARecoveryServicesVault() {
        String vaultApi = "?api-version=2025-08-01";
        String body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"},"
                + "\"properties\":{\"publicNetworkAccess\":\"Enabled\"}}";
        json("{\"location\":\"eastus\"}").when().put(group("rg-rsv") + API).then().statusCode(201);
        String vault = group("rg-rsv") + "/providers/Microsoft.RecoveryServices/vaults/cascade-rsv";
        json(body).when().put(vault + vaultApi).then().statusCode(201);

        given().when().get(group("rg-rsv") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(vault));

        given().when().delete(group("rg-rsv") + API).then().statusCode(202);

        given().when().get(vault + vaultApi).then().statusCode(404);
        given().when().get(vault + "/backupPolicies" + vaultApi).then().statusCode(404);
    }

    /**
     * An IoT hub is listed with its group and deleted with it, its devices too, and its global name is free again: a
     * hub created again under the name has an empty registry.
     */
    @Test
    void theCascadeDeletesAnIotHubAndFreesItsName() {
        String iotApi = "?api-version=2023-06-30";
        String body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"S1\"}}";
        json("{\"location\":\"eastus\"}").when().put(group("rg-iothub") + API).then().statusCode(201);
        String hub = group("rg-iothub") + "/providers/Microsoft.Devices/IotHubs/cascade-hub";
        json(body).when().put(hub + iotApi).then().statusCode(201);
        String ownerKey = given().when().post(hub + "/listkeys" + iotApi).then().statusCode(200)
            .extract().path("value.find { it.keyName == 'iothubowner' }.primaryKey");
        json("{\"deviceId\": \"d1\"}").header("Host", "cascade-hub.azure-devices.net")
            .header("Authorization", IotHubTestClient.token("cascade-hub.azure-devices.net", "iothubowner", ownerKey))
            .when().put("/devices/d1" + IotHubTestClient.SERVICE_API).then().statusCode(200);

        given().when().get(group("rg-iothub") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(hub));

        given().when().delete(group("rg-iothub") + API).then().statusCode(202);

        given().when().get(hub + iotApi).then().statusCode(404);
        String recreated = group("rg-other") + "/providers/Microsoft.Devices/IotHubs/cascade-hub";
        json(body).when().put(recreated + iotApi).then().statusCode(201);
        given().when().get(recreated + "/IotHubStats" + iotApi).then().statusCode(200)
            .body("totalDeviceCount", equalTo(0));
    }

    /**
     * A Service Bus namespace is listed with its group and deleted with it, its queue on the broker too, and its
     * global name is free again.
     */
    @Test
    void theCascadeDeletesAServiceBusNamespaceWithItsQueueAndFreesItsName() {
        String sbApi = "?api-version=2024-01-01";
        String body = "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"}}";
        json("{\"location\":\"eastus\"}").when().put(group("rg-sb") + API).then().statusCode(201);
        String namespace = group("rg-sb") + "/providers/Microsoft.ServiceBus/namespaces/cascade-sbns";
        json(body).when().put(namespace + sbApi).then().statusCode(201);
        json("{\"properties\":{}}").when().put(namespace + "/queues/orders" + sbApi).then().statusCode(200);

        given().when().get(group("rg-sb") + "/resources" + API)
            .then().statusCode(200)
            .body("value.id", hasItem(namespace));

        given().when().delete(group("rg-sb") + API).then().statusCode(202);

        given().when().get("/devstoreaccount1-servicebus/cascade-sbns/queues/orders").then().statusCode(404);
        json(body).when().put(group("rg-other") + "/providers/Microsoft.ServiceBus/namespaces/cascade-sbns" + sbApi)
            .then().statusCode(201);
    }

    /** Azure answers 400, not 409, for a NAT gateway, public IP or prefix in use, and that blocks the group too. */
    @Test
    void aNatGatewayGoesWithItsGroupUnlessAnotherGroupUsesIt() {
        String networkApi = "?api-version=2025-01-01";
        String gateways = group("rg-nat") + "/providers/Microsoft.Network/natGateways/";
        String address = group("rg-nat") + "/providers/Microsoft.Network/publicIPAddresses/ip";
        String vnet = "/providers/Microsoft.Network/virtualNetworks/v";
        for (String name : new String[] {"rg-nat", "rg-vnet"}) {
            json("{\"location\":\"eastus\"}").when().put(group(name) + API).then().statusCode(201);
        }
        json("{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"}}").when().put(address + networkApi)
            .then().statusCode(200);
        json("{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard\"},\"properties\":{\"publicIpAddresses\":"
            + "[{\"id\":\"" + address + "\"}]}}").when().put(gateways + "g" + networkApi).then().statusCode(201);
        json("{\"location\":\"eastus\",\"properties\":{\"subnets\":[{\"name\":\"a\",\"properties\":{"
            + "\"natGateway\":{\"id\":\"" + gateways + "g\"}}}]}}")
            .when().put(group("rg-vnet") + vnet + networkApi).then().statusCode(200);

        given().when().delete(group("rg-nat") + API).then().statusCode(202);
        given().when().get(group("rg-nat") + API).then().statusCode(200);
        given().when().get(gateways + "g" + networkApi).then().statusCode(200);

        given().when().delete(group("rg-vnet") + API).then().statusCode(202);
        given().when().delete(group("rg-nat") + API).then().statusCode(202);
        given().when().get(group("rg-nat") + API).then().statusCode(404);
    }
}
