package io.floci.az.services.network;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class StorageDnsTest {
    private static final String GROUP = "/subscriptions/test-sub/resourceGroups/dns/providers/";
    private static final String BASE = GROUP + "Microsoft.Network/";
    private static final String ZONE = BASE + "privateDnsZones/privatelink.blob.core.windows.net";
    private static final String PE = BASE + "privateEndpoints/blob";
    private static final String LINK = ZONE + "/virtualNetworkLinks/link";
    private static final String VNET = BASE + "virtualNetworks/lab";
    private static final String CONFIG = PE + "/privateDnsZoneGroups/default";
    private static final String API = "?api-version=2024-05-01";

    @Inject
    NetworkService network;

    private void put(String path, Map<String, Object> properties) {
        given().contentType("application/json").body(Map.of("location", "global", "properties", properties))
                .put(path + API).then().statusCode(org.hamcrest.Matchers.anyOf(equalTo(200), equalTo(201)));
    }

    private void endpoint(String ip) {
        put(PE, Map.of("subnet", Map.of("id", VNET + "/subnets/default"),
                "ipConfigurations", List.of(Map.of("properties", Map.of("privateIPAddress", ip))),
                "privateLinkServiceConnections", List.of(Map.of("properties", Map.of(
                        "privateLinkServiceId", GROUP + "Microsoft.Storage/storageAccounts/labdata",
                        "groupIds", List.of("blob"))))));
    }

    @Test
    void manualRecordSurvivesEndpointDeletion() {
        given().post("/_floci/state/reset").then().statusCode(200);
        put(ZONE, Map.of());
        put(ZONE + "/A/labdata", Map.of("ttl", 60, "aRecords", List.of(Map.of("ipv4Address", "10.1.0.9"))));
        endpoint("10.1.0.4");
        put(CONFIG, Map.of("privateDnsZoneConfigs", List.of(Map.of("properties", Map.of("privateDnsZoneId", ZONE)))));
        given().get(ZONE + "/A" + API).then().body("value.size()", equalTo(1));
        given().delete(PE + API).then().statusCode(200);
        given().get(ZONE + "/A/labdata" + API).then().body("properties.aRecords[0].ipv4Address", equalTo("10.1.0.9"));
    }

    @Test
    void followsEndpointZoneGroupAndVnetLink() {
        given().post("/_floci/state/reset").then().statusCode(200);
        put(ZONE, Map.of());
        endpoint("10.1.0.4");
        Map<String, Object> config = Map.of("privateDnsZoneConfigs",
                List.of(Map.of("properties", Map.of("privateDnsZoneId", ZONE))));
        put(CONFIG, config);
        String host = "labdata.blob.core.windows.net";
        String record = ZONE + "/A/labdata" + API;
        given().get(record).then().statusCode(200).body("properties.aRecords[0].ipv4Address", equalTo("10.1.0.4"));
        assertEquals(Optional.empty(), network.storageAddress(host));
        put(LINK, Map.of("virtualNetwork", Map.of("id", VNET)));
        assertEquals(Optional.of("10.1.0.4"), network.storageAddress(host));
        put(LINK, Map.of("virtualNetwork", Map.of("id", VNET + "-other")));
        assertEquals(Optional.empty(), network.storageAddress(host));
        put(LINK, Map.of("virtualNetwork", Map.of("id", VNET)));
        put(CONFIG, Map.of("privateDnsZoneConfigs", List.of()));
        given().get(record).then().statusCode(404);
        put(CONFIG, config);
        endpoint("10.1.0.8");
        assertEquals(Optional.of("10.1.0.8"), network.storageAddress("labdata.privatelink.blob.core.windows.net"));
        given().get(ZONE + "/A" + API).then().body("value[0].properties.aRecords[0].ipv4Address", equalTo("10.1.0.8"));
        given().delete(CONFIG + API).then().statusCode(200);
        given().get(record).then().statusCode(404);
        put(CONFIG, config);
        given().delete(PE + API).then().statusCode(200);
        given().get(record).then().statusCode(404);
        assertEquals(Optional.empty(), network.storageAddress(host));
    }
}
