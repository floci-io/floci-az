package io.floci.az.testing;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/** Provisions a mocked VM whose NIC matches the loopback peer used by test HTTP clients. */
public final class ImdsVmFixture {
    private ImdsVmFixture() {
    }

    public static String attachSystemAssigned(String subscription, String resourceGroup, String vmName) {
        return attach(subscription, resourceGroup, vmName, Map.of("type", "SystemAssigned"));
    }

    public static String attachUserAssigned(String subscription, String resourceGroup, String vmName,
                                            String identityResourceId) {
        return attach(subscription, resourceGroup, vmName, Map.of(
                "type", "UserAssigned",
                "userAssignedIdentities", Map.of(identityResourceId, Map.of())));
    }

    private static String attach(String subscription, String resourceGroup, String vmName,
                                 Map<String, Object> identity) {
        String base = "/subscriptions/" + subscription + "/resourceGroups/" + resourceGroup;
        String nic = base + "/providers/Microsoft.Network/networkInterfaces/" + vmName + "-imds-nic";
        String vm = base + "/providers/Microsoft.Compute/virtualMachines/" + vmName;

        given().contentType("application/json").body(Map.of(
                        "location", "eastus",
                        "properties", Map.of("ipConfigurations", List.of(Map.of(
                                "name", "ipconfig1",
                                "properties", Map.of("privateIPAddress", "127.0.0.1"))))))
                .when().put(nic + "?api-version=2024-05-01").then().statusCode(200);

        given().contentType("application/json").body(Map.of(
                        "location", "eastus",
                        "identity", identity,
                        "properties", Map.of("networkProfile", Map.of(
                                "networkInterfaces", List.of(Map.of("id", nic))))))
                .when().put(vm + "?api-version=2024-11-01").then().statusCode(201);
        return vm;
    }
}
