package io.floci.az.services.network;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SubnetAddressesTest {
    private static final String ROOT = "/subscriptions/sub-ip/resourceGroups/rg-ip/providers/Microsoft.Network/";
    private static final String VNET = ROOT + "virtualNetworks/vnet-ip";
    private static final String NIC = ROOT + "networkInterfaces/";
    private static final String API = "?api-version=2024-05-01";
    private static final String IP = "properties.ipConfigurations[0].properties.privateIPAddress";

    @BeforeEach
    void createNetwork() {
        given().post("/_admin/reset").then().statusCode(204);
        put(VNET, Map.of("addressSpace", Map.of("addressPrefixes", List.of("10.61.0.0/16"))))
            .then().statusCode(200);
        put(VNET + "/subnets/tiny", Map.of("addressPrefix", "10.61.8.0/29")).then().statusCode(200);
        put(VNET + "/subnets/apps", Map.of("addressPrefixes", List.of("10.61.9.0/24"))).then().statusCode(200);
    }

    private static Response put(String id, Map<String, ?> properties) {
        return given().contentType("application/json").body(Map.of("location", "eastus", "properties", properties))
                .when().put(id + API);
    }

    private static Map<String, ?> config(String name, String subnet, String ip) {
        Map<String, String> sub = Map.of("id", VNET + "/subnets/" + subnet);
        return Map.of("name", name, "properties", ip == null
                ? Map.of("subnet", sub, "privateIPAllocationMethod", "Dynamic")
                : Map.of("subnet", sub, "privateIPAllocationMethod", "Static", "privateIPAddress", ip));
    }

    private static Response nic(String name, String subnet, String address) {
        return put(NIC + name, Map.of("ipConfigurations", List.of(config("primary", subnet, address))));
    }

    @Test
    void missingSubnetCannotCreateOrReplaceANic() {
        nic("absent", "missing", null).then().statusCode(400).body("error.code", equalTo("InvalidResourceReference"));
        given().get(NIC + "absent" + API).then().statusCode(404);
        nic("plan", "tiny", null).then().statusCode(200);
        nic("plan", "missing", null).then().statusCode(400);
        given().get(NIC + "plan" + API).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
    }

    @Test
    void boundsDuplicatesExhaustionAndReuseRespectTheSubnet() {
        for (String invalid : List.of("10.61.8.0", "10.61.8.3", "10.61.8.7", "10.61.9.4", "not-an-ip")) {
            nic("invalid", "tiny", invalid).then().statusCode(400);
        }
        nic("static-nic", "tiny", "10.61.8.5").then().statusCode(200);
        nic("duplicate", "TINY", "10.61.8.5").then().statusCode(400).body("error.code", equalTo("PrivateIPAddressIsAllocated"));
        nic("plan", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
        nic("apply", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.6"));
        nic("extra", "tiny", null).then().statusCode(400).body("error.code", equalTo("SubnetIsFull"));
        nic("PLAN", "TINY", null).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
        given().delete(NIC + "static-nic" + API).then().statusCode(200);
        nic("extra", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.5"));
        nic("plan", "apps", null).then().statusCode(200).body(IP, equalTo("10.61.9.4"));
        nic("reuse", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
    }

    @Test
    void configurationOrderDoesNotStealAnExistingClaim() {
        nic("plan", "tiny", null).then().statusCode(200);
        put(NIC + "plan", Map.of("ipConfigurations", List.of(config("new", "tiny", null),
                config("primary", "tiny", null), config("fixed", "tiny", "10.61.8.5"))))
                .then().statusCode(200).body(IP, equalTo("10.61.8.6"))
                .body("properties.ipConfigurations[1].properties.privateIPAddress", equalTo("10.61.8.4"));
    }

    @Test
    void firewallAndNicShareTheSameAddressInventory() {
        put(VNET + "/subnets/AzureFirewallSubnet", Map.of("addressPrefix", "10.61.4.0/26")).then().statusCode(200);
        String firewall = ROOT + "azureFirewalls/fw1";
        Map<String, ?> fields = Map.of("ipConfigurations", List.of(config("primary", "AzureFirewallSubnet", null)));
        put(firewall, fields).then().statusCode(200).body(IP, equalTo("10.61.4.4"));
        given().get(firewall + API).then().statusCode(200).body(IP, equalTo("10.61.4.4"));
        nic("conflict", "AzureFirewallSubnet", "10.61.4.4").then().statusCode(400);
        put(firewall, fields).then().statusCode(200).body(IP, equalTo("10.61.4.4"));
    }

    @Test
    void endpointReservesAnAddressUntilDeleted() {
        String endpoint = ROOT + "privateEndpoints/storage";
        Map<String, ?> props = Map.of("subnet", Map.of("id", VNET + "/subnets/tiny"));
        String id = put(endpoint, props).then().statusCode(201).extract().path("properties.networkInterfaces[0].id");
        given().get(id + API).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
        nic("other", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.5"));
        put(endpoint, props).then().statusCode(200).body("properties.networkInterfaces[0].id", equalTo(id));
        given().get(id + API).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
        given().delete(endpoint + API).then().statusCode(200);
        nic("next", "tiny", null).then().statusCode(200).body(IP, equalTo("10.61.8.4"));
    }

    @Test
    void parallelRequestsGetDistinctUsableAddresses() {
        String body = """
                {"location":"eastus","properties":{"ipConfigurations":[{"name":"main","properties":{
                  "subnet":{"id":"%s/subnets/apps"},"privateIPAllocationMethod":"Dynamic"}}]}}
                """.formatted(VNET);
        List<CompletableFuture<Response>> tasks = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String name = "concurrent-" + i;
            tasks.add(CompletableFuture.supplyAsync(() ->
                    given().contentType("application/json").body(body).put(NIC + name + API)));
        }
        Set<String> values = new HashSet<>();
        for (CompletableFuture<Response> task : tasks) {
            String ip = task.join().then().statusCode(200).extract().path(IP);
            assertTrue(ip.startsWith("10.61.9."));
            assertTrue(values.add(ip));
        }
        assertEquals(12, values.size());
    }
}
