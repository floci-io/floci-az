package io.floci.az.services.network;

import io.floci.az.testing.StrictNamesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(StrictNamesProfile.class)
@DisplayName("Network: parity-overrides.strict-names refuses names outside resource-name-rules.md")
class NetworkStrictNamesTest {

    private static final String BASE = "/subscriptions/sub-names/resourceGroups/rg/providers/Microsoft.Network/";
    private static final String API = "?api-version=2023-09-01";
    private static final String BODY = "{\"location\":\"eastus\"}";

    private static void assertRefused(String path) {
        given().contentType("application/json").body(BODY).when().put(BASE + path + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidResourceName"));
    }

    private static void assertAccepted(String path) {
        String payload = BODY;
        if (path.startsWith("networkInterfaces/")) {
            payload = """
                    {"location":"eastus","properties":{"ipConfigurations":[{"name":"primary","properties":{
                      "subnet":{"id":"%svirtualNetworks/nic-test/subnets/apps"}}}]}}
                    """.formatted(BASE);
        }
        given().contentType("application/json").body(payload).when().put(BASE + path + API)
            .then().statusCode(200);
    }

    @Test
    void aVirtualNetworkNameOutsideTheRuleIsRefused() {
        for (String bad : new String[] {"v", "-vnet", "vnet-", "vnet.", "has space", "x".repeat(65)}) {
            assertRefused("virtualNetworks/" + bad);
        }
        assertAccepted("virtualNetworks/good_vnet.1-a_");
    }

    @Test
    void aSubnetNameOutsideTheRuleIsRefused() {
        assertAccepted("virtualNetworks/subnet-host");
        for (String bad : new String[] {"_subnet", "subnet-", "x".repeat(81)}) {
            assertRefused("virtualNetworks/subnet-host/subnets/" + bad);
        }
        assertAccepted("virtualNetworks/subnet-host/subnets/s");
    }

    @Test
    void nicPublicIpAndNsgNamesOutsideTheRuleAreRefused() {
        assertAccepted("virtualNetworks/nic-test");
        given().contentType("application/json").body("{\"properties\":{\"addressPrefix\":\"10.61.1.0/24\"}}")
            .put(BASE + "virtualNetworks/nic-test/subnets/apps" + API).then().statusCode(200);
        for (String type : new String[] {"networkInterfaces", "publicIPAddresses", "networkSecurityGroups"}) {
            assertRefused(type + "/bad!name");
            assertRefused(type + "/" + "x".repeat(81));
            assertAccepted(type + "/" + "x".repeat(80));
            assertAccepted(type + "/n");
        }
    }
}
