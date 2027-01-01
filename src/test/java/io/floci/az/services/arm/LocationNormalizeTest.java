package io.floci.az.services.arm;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@code parity-overrides.location-normalize} alone: a display-name location is stored and echoed canonically by
 * every service, and the names built from it (the ACI FQDN, the AKS FQDN and node resource group) use the
 * canonical form too. Rewriting the location leaves the rest of the body as it was sent, so whether a body with content
 * after its JSON value is accepted does not depend on how its location is spelled.
 */
@QuarkusTest
@TestProfile(LocationNormalizeTest.NormalizeOnly.class)
@DisplayName("ARM locations: location-normalize override alone")
class LocationNormalizeTest {

    public static class NormalizeOnly implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                "floci-az.parity-overrides.location-normalize", "true",
                "floci-az.services.aci.mocked", "true",
                "floci-az.services.aks.mocked", "true");
        }
    }

    private static final String SUB = "7a1d0000-0000-4000-8000-00000000c0d2";
    private static final String RG = "/subscriptions/" + SUB + "/resourceGroups/rg-loc";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void aStorageAccountSentWithADisplayNameIsStoredCanonically() {
        String account = RG + "/providers/Microsoft.Storage/storageAccounts/locnormacct01";
        given().contentType("application/json")
            .body("{\"location\":\"East US 2\",\"kind\":\"StorageV2\",\"sku\":{\"name\":\"Standard_LRS\"}}")
            .when().put(account + "?api-version=2023-01-01").then().statusCode(200)
            .body("location", equalTo("eastus2"));
        given().when().get(account + "?api-version=2023-01-01").then().statusCode(200)
            .body("location", equalTo("eastus2"));
    }

    @Test
    void theAciFqdnUsesTheCanonicalLocation() {
        given().contentType("application/json").body("""
                {
                  "location": "West Europe",
                  "properties": {
                    "containers": [{"name": "app", "properties": {"image": "busybox:latest"}}],
                    "osType": "linux",
                    "ipAddress": {"type": "public", "ports": [{"port": 80, "protocol": "tcp"}],
                                  "dnsNameLabel": "locapp"}
                  }
                }
                """)
            .when().put(RG + "/providers/Microsoft.ContainerInstance/containerGroups/locgroup?api-version=2023-05-01")
            .then().statusCode(201)
            .body("location", equalTo("westeurope"))
            .body("properties.ipAddress.fqdn", equalTo("locapp.westeurope.azurecontainer.io"));
    }

    @Test
    void theAksFqdnAndNodeResourceGroupUseTheCanonicalLocation() {
        given().contentType("application/json").body("""
                {
                  "location": "East US",
                  "properties": {
                    "kubernetesVersion": "1.29",
                    "dnsPrefix": "locaks",
                    "agentPoolProfiles": [{"name": "nodepool1", "count": 1, "vmSize": "Standard_DS2_v2",
                                           "osType": "Linux", "mode": "System"}]
                  }
                }
                """)
            .when().put(RG + "/providers/Microsoft.ContainerService/managedClusters/loccluster?api-version=2024-04-01")
            .then().statusCode(201)
            .body("location", equalTo("eastus"))
            .body("properties.fqdn", endsWith(".hcp.eastus.azmk8s.io"))
            .body("properties.nodeResourceGroup", equalTo("MC_rg-loc_loccluster_eastus"));
    }

    @Test
    void aPrivateDnsZoneIsGlobalWhateverItsCasing() {
        given().contentType("application/json").body("{\"location\":\"Global\"}")
            .when().put(RG + "/providers/Microsoft.Network/privateDnsZones/loc.example?api-version=2020-06-01")
            .then().statusCode(201)
            .body("location", equalTo("global"));
    }

    @Test
    void aStrictHandlerAcceptsTrailingContentWhateverTheLocationsSpelling() {
        for (String location : new String[] {"Global", "global"}) {
            // Azure compares names without case, so the location cannot tell the two groups apart.
            String group = location.equals("Global") ? "ag-display" : "ag-canonical";
            given().contentType("application/json")
                .body("{\"location\":\"" + location + "\",\"properties\":{\"groupShortName\":\"ag1\","
                    + "\"enabled\":true}} trailing")
                .when().put(RG + "/providers/Microsoft.Insights/actionGroups/" + group + "?api-version=2023-01-01")
                .then().statusCode(201)
                .body("location", equalTo("global"))
                .body("properties.groupShortName", equalTo("ag1"));
        }
    }

    @Test
    void aUtf16BodyWithADisplayNameIsStoredCanonicallyAndKeepsItsTrailingContent() {
        given().contentType("application/json")
            .body("{\"location\":\"East US\"} trailing".getBytes(StandardCharsets.UTF_16LE))
            .when().put("/subscriptions/" + SUB + "/resourcegroups/rg-utf16?api-version=2021-04-01")
            .then().statusCode(201)
            .body("location", equalTo("eastus"));
    }

    @Test
    void aLenientHandlerAcceptsTrailingContentWhateverTheLocationsSpelling() {
        for (String location : new String[] {"East US", "eastus"}) {
            String group = "/subscriptions/" + SUB + "/resourcegroups/rg-trailing-" + location.replace(" ", "");
            given().contentType("application/json")
                .body("{\"location\":\"" + location + "\"} trailing")
                .when().put(group + "?api-version=2021-04-01")
                .then().statusCode(201)
                .body("location", equalTo("eastus"));
        }
    }
}
