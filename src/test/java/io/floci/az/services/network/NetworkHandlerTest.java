package io.floci.az.services.network;

import io.quarkus.test.junit.QuarkusTest;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;

@QuarkusTest
@DisplayName("NetworkHandler - ARM Virtual Network compatibility")
class NetworkHandlerTest {

    private static final String SUB = "test-sub-net";
    private static final String RG = "test-rg-net";
    private static final String API = "?api-version=2024-05-01";
    private static final String BASE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.Network";

    @BeforeEach
    void reset() {
        given().when().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    @DisplayName("A public IP with a domainNameLabel returns dnsSettings.fqdn in its location's cloudapp zone")
    void publicIpDomainNameLabelGetsFqdn() {
        String body = """
                {
                  "location": "East US",
                  "sku": {"name": "Standard"},
                  "properties": {
                    "publicIPAllocationMethod": "Static",
                    "dnsSettings": {"domainNameLabel": "mylabel123", "fqdn": "sent.by.client"}
                  }
                }
                """;
        given().contentType("application/json").body(body)
                .when().put(BASE + "/publicIPAddresses/pip1" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings.domainNameLabel", equalTo("mylabel123"))
                .body("properties.dnsSettings.fqdn", equalTo("mylabel123.eastus.cloudapp.azure.com"));

        given().when().get(BASE + "/publicIPAddresses/pip1" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings.fqdn", equalTo("mylabel123.eastus.cloudapp.azure.com"));

        // Dropping the label drops the name: no stale fqdn survives the update.
        given().contentType("application/json")
                .body("""
                        {"location": "eastus", "properties": {"publicIPAllocationMethod": "Static",
                          "dnsSettings": {"fqdn": "mylabel123.eastus.cloudapp.azure.com"}}}
                        """)
                .when().put(BASE + "/publicIPAddresses/pip1" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings.fqdn", Matchers.nullValue());
    }

    @Test
    @DisplayName("A public IP with a blank location gets no fqdn")
    void publicIpWithBlankLocationHasNoFqdn() {
        given().contentType("application/json")
                .body("""
                        {"location": "   ", "properties": {"publicIPAllocationMethod": "Static",
                          "dnsSettings": {"domainNameLabel": "blankloc"}}}
                        """)
                .when().put(BASE + "/publicIPAddresses/pip-blank" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings.domainNameLabel", equalTo("blankloc"))
                .body("properties.dnsSettings.fqdn", Matchers.nullValue());
    }

    @Test
    @DisplayName("A scoped domainNameLabel gets a hash, shared within its tenant, subscription or resource group")
    void scopedDomainNameLabelGetsAHashPerScope() {
        String tenant1 = scopedFqdn(RG, "t1", "TenantReuse");
        String tenant2 = scopedFqdn("other-rg-net", "t2", "TenantReuse");
        String sub1 = scopedFqdn(RG, "s1", "SubscriptionReuse");
        String sub2 = scopedFqdn("other-rg-net", "s2", "SubscriptionReuse");
        String rg1 = scopedFqdn(RG, "r1", "ResourceGroupReuse");
        String rg2 = scopedFqdn(RG, "r2", "ResourceGroupReuse");
        String rgOther = scopedFqdn("other-rg-net", "r3", "ResourceGroupReuse");

        org.junit.jupiter.api.Assertions.assertTrue(
                tenant1.matches("scoped\\.[a-z]{16}\\.eastus\\.sysgen\\.cloudapp\\.azure\\.com"), tenant1);
        org.junit.jupiter.api.Assertions.assertEquals(tenant1, tenant2);
        org.junit.jupiter.api.Assertions.assertEquals(sub1, sub2);
        org.junit.jupiter.api.Assertions.assertEquals(rg1, rg2);
        org.junit.jupiter.api.Assertions.assertNotEquals(rg1, rgOther);
        org.junit.jupiter.api.Assertions.assertNotEquals(tenant1, sub1);
        org.junit.jupiter.api.Assertions.assertNotEquals(sub1, rg1);

        // Another subscription of the same tenant: the tenant's hash, a subscription hash of its own.
        org.junit.jupiter.api.Assertions.assertEquals(tenant1, scopedFqdnIn("other-sub-net", RG, "t3", "TenantReuse"));
        org.junit.jupiter.api.Assertions.assertNotEquals(sub1,
                scopedFqdnIn("other-sub-net", RG, "s3", "SubscriptionReuse"));
    }

    @Test
    @DisplayName("A NoReuse label gets its own hash, kept across updates and new after the IP is recreated")
    void noReuseDomainNameLabelHashIsPerPublicIp() {
        String first = scopedFqdn(RG, "n1", "NoReuse");
        String other = scopedFqdn(RG, "n2", "NoReuse");
        org.junit.jupiter.api.Assertions.assertTrue(
                first.matches("scoped\\.[a-z]{16}\\.eastus\\.sysgen\\.cloudapp\\.azure\\.com"), first);
        org.junit.jupiter.api.Assertions.assertNotEquals(first, other);

        org.junit.jupiter.api.Assertions.assertEquals(first, scopedFqdn(RG, "n1", "NoReuse"));

        given().when().delete(BASE + "/publicIPAddresses/n1" + API).then().statusCode(Matchers.oneOf(200, 202, 204));
        org.junit.jupiter.api.Assertions.assertNotEquals(first, scopedFqdn(RG, "n1", "NoReuse"));
    }

    @Test
    @DisplayName("A domainNameLabelScope outside Azure's four gets no fqdn")
    void unknownDomainNameLabelScopeHasNoFqdn() {
        given().contentType("application/json")
                .body(scopedBody("SomethingElse"))
                .when().put(BASE + "/publicIPAddresses/pip-odd" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings.domainNameLabelScope", equalTo("SomethingElse"))
                .body("properties.dnsSettings.fqdn", Matchers.nullValue());
    }

    private static String scopedBody(String scope) {
        return """
                {"location": "eastus", "properties": {"publicIPAllocationMethod": "Static",
                  "dnsSettings": {"domainNameLabel": "scoped", "domainNameLabelScope": "%s"}}}
                """.formatted(scope);
    }

    private static String scopedFqdn(String rg, String name, String scope) {
        return scopedFqdnIn(SUB, rg, name, scope);
    }

    private static String scopedFqdnIn(String sub, String rg, String name, String scope) {
        String base = "/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/Microsoft.Network";
        return given().contentType("application/json").body(scopedBody(scope))
                .when().put(base + "/publicIPAddresses/" + name + API)
                .then().statusCode(200)
                .extract().path("properties.dnsSettings.fqdn");
    }

    @Test
    @DisplayName("A public IP without dnsSettings gets none")
    void publicIpWithoutDnsSettingsHasNoFqdn() {
        given().contentType("application/json")
                .body("""
                        {"location": "westus", "properties": {"publicIPAllocationMethod": "Static"}}
                        """)
                .when().put(BASE + "/publicIPAddresses/pip2" + API)
                .then().statusCode(200)
                .body("properties.dnsSettings", Matchers.nullValue());
    }

    @Test
    void virtualNetworkLifecycleAndSubnetListing() {
        String vnetBody = """
                {
                  "location": "eastus",
                  "tags": {"env": "test"},
                  "properties": {
                    "addressSpace": {
                      "addressPrefixes": ["10.10.0.0/16"]
                    }
                  }
                }
                """;

        given().contentType("application/json").body(vnetBody)
                .when().put(BASE + "/virtualNetworks/vnet1" + API)
                .then().statusCode(200)
                .body("name", equalTo("vnet1"))
                .body("type", equalTo("Microsoft.Network/virtualNetworks"))
                .body("location", equalTo("eastus"))
                .body("tags.env", equalTo("test"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.addressSpace.addressPrefixes", hasItem("10.10.0.0/16"));

        given().when().get(BASE + "/virtualNetworks" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("vnet1"));

        String subnetBody = """
                {
                  "properties": {
                    "addressPrefix": "10.10.1.0/24"
                  }
                }
                """;

        given().contentType("application/json").body(subnetBody)
                .when().put(BASE + "/virtualNetworks/vnet1/subnets/default" + API)
                .then().statusCode(200)
                .body("name", equalTo("default"))
                .body("type", equalTo("Microsoft.Network/virtualNetworks/subnets"))
                .body("properties.addressPrefix", equalTo("10.10.1.0/24"))
                .body("properties.provisioningState", equalTo("Succeeded"));

        given().when().get(BASE + "/virtualNetworks/vnet1/subnets" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("default"));

        given().when().delete(BASE + "/virtualNetworks/vnet1" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/virtualNetworks/vnet1" + API)
                .then().statusCode(404)
                .body("error.code", equalTo("ResourceNotFound"));
    }

    private void createTestSubnet(String name) {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"addressSpace\":{\"addressPrefixes\":[\"10.10.0.0/16\"]}}}")
                .when().put(BASE + "/virtualNetworks/vnet1" + API).then().statusCode(200);
        given().contentType("application/json").body("{\"properties\":{\"addressPrefix\":\"10.10.1.0/24\"}}")
                .when().put(BASE + "/virtualNetworks/vnet1/subnets/" + name + API).then().statusCode(200);
    }

    @Test
    void networkInterfaceSynthesizesPrivateIpForVmCompatibility() {
        createTestSubnet("default");
        String nicBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "ipConfigurations": [
                      {
                        "name": "ipconfig1",
                        "properties": {
                          "subnet": {
                            "id": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/virtualNetworks/vnet1/subnets/default"
                          }
                        }
                      }
                    ]
                  }
                }
                """;

        given().contentType("application/json").body(nicBody)
                .when().put(BASE + "/networkInterfaces/nic1" + API)
                .then().statusCode(200)
                .body("name", equalTo("nic1"))
                .body("type", equalTo("Microsoft.Network/networkInterfaces"))
                .body("properties.ipConfigurations[0].properties.privateIPAddress", equalTo("10.10.1.4"))
                .body("properties.ipConfigurations[0].properties.privateIPAllocationMethod", equalTo("Dynamic"))
                .body("properties.ipConfigurations[0].properties.primary", equalTo(true))
                .body("properties.ipConfigurations[0].properties.provisioningState", equalTo("Succeeded"));
    }

    @Test
    void dnsZoneAndRecordSetsLifecycleAndConcurrency() {
        String zoneBody = """
                {
                  "location": "global",
                  "tags": {"project": "floci"},
                  "properties": {
                    "zoneType": "Public"
                  }
                }
                """;

        // 1. Create DNS Zone
        given().contentType("application/json").body(zoneBody)
                .when().put(BASE + "/dnsZones/example.com" + API)
                .then().statusCode(201)
                .body("name", equalTo("example.com"))
                .body("type", equalTo("Microsoft.Network/dnszones"))
                .body("location", equalTo("global"))
                .body("tags.project", equalTo("floci"))
                .body("properties.zoneType", equalTo("Public"))
                .body("properties.numberOfRecordSets", equalTo(2))
                .body("properties.nameServers", hasSize(4));

        // 2. Get default SOA and NS records
        given().when().get(BASE + "/dnsZones/example.com/SOA/@" + API)
                .then().statusCode(200)
                .body("name", equalTo("@"))
                .body("type", equalTo("Microsoft.Network/dnszones/SOA"))
                .body("properties.fqdn", equalTo("example.com."))
                .body("properties.SOARecord.host", equalTo("ns1-01.azure-dns.com."));

        given().when().get(BASE + "/dnsZones/example.com/NS/@" + API)
                .then().statusCode(200)
                .body("name", equalTo("@"))
                .body("type", equalTo("Microsoft.Network/dnszones/NS"))
                .body("properties.fqdn", equalTo("example.com."))
                .body("properties.NSRecords[0].nsdname", equalTo("ns1-01.azure-dns.com."));

        // 3. Create A Record Set
        String aRecordBody = """
                {
                  "properties": {
                    "TTL": 600,
                    "ARecords": [
                      {"ipv4Address": "192.168.1.1"}
                    ]
                  }
                }
                """;

        String etag = given().contentType("application/json").body(aRecordBody)
                .when().put(BASE + "/dnsZones/example.com/A/www" + API)
                .then().statusCode(201)
                .body("name", equalTo("www"))
                .body("type", equalTo("Microsoft.Network/dnszones/A"))
                .body("properties.fqdn", equalTo("www.example.com."))
                .body("properties.TTL", equalTo(600))
                .body("properties.ARecords[0].ipv4Address", equalTo("192.168.1.1"))
                .extract().path("etag");

        // 4. Verify parent zone record count incremented to 3
        given().when().get(BASE + "/dnsZones/example.com" + API)
                .then().statusCode(200)
                .body("properties.numberOfRecordSets", equalTo(3));

        // 5. Test concurrency checks
        // PUT with wrong If-Match should fail
        given().contentType("application/json").body(aRecordBody)
                .header("If-Match", "\"wrong-etag\"")
                .when().put(BASE + "/dnsZones/example.com/A/www" + API)
                .then().statusCode(412);

        // PUT with If-None-Match: * should fail
        given().contentType("application/json").body(aRecordBody)
                .header("If-None-Match", "*")
                .when().put(BASE + "/dnsZones/example.com/A/www" + API)
                .then().statusCode(412);

        // PUT with correct If-Match should succeed
        String newEtag = given().contentType("application/json")
                .body("""
                      {
                        "properties": {
                          "TTL": 300,
                          "aRecords": [{"ipv4Address": "10.0.0.1"}]
                        }
                      }
                      """)
                .header("If-Match", etag)
                .when().put(BASE + "/dnsZones/example.com/A/www" + API)
                .then().statusCode(200)
                .body("properties.TTL", equalTo(300))
                .body("properties.ARecords[0].ipv4Address", equalTo("10.0.0.1"))
                .extract().path("etag");

        // 6. Create CNAME and TXT records
        given().contentType("application/json")
                .body("""
                      {
                        "properties": {
                          "TTL": 3600,
                          "cnameRecord": {"cname": "www.example.com"}
                        }
                      }
                      """)
                .when().put(BASE + "/dnsZones/example.com/CNAME/alias" + API)
                .then().statusCode(201);

        given().contentType("application/json")
                .body("""
                      {
                        "properties": {
                          "TTL": 3600,
                          "txtRecords": [{"value": ["v=spf1 include:spf.protection.outlook.com -all"]}]
                        }
                      }
                      """)
                .when().put(BASE + "/dnsZones/example.com/TXT/@" + API)
                .then().statusCode(201);

        // 7. List all record sets
        given().when().get(BASE + "/dnsZones/example.com/recordsets" + API)
                .then().statusCode(200)
                .body("value", hasSize(5)); // SOA@, NS@, A/www, CNAME/alias, TXT@

        // 8. List record sets by type
        given().when().get(BASE + "/dnsZones/example.com/A" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("www"));

        // 9. Try to delete default root NS record (should fail)
        given().when().delete(BASE + "/dnsZones/example.com/NS/@" + API)
                .then().statusCode(400)
                .body("error.code", equalTo("BadRequest"));

        // 10. Delete custom A record
        given().when().delete(BASE + "/dnsZones/example.com/A/www" + API)
                .then().statusCode(200);

        // Parent zone count decremented back to 4 (NS@, SOA@, CNAME/alias, TXT@)
        given().when().get(BASE + "/dnsZones/example.com" + API)
                .then().statusCode(200)
                .body("properties.numberOfRecordSets", equalTo(4));

        // 11. Delete DNS Zone
        given().when().delete(BASE + "/dnsZones/example.com" + API)
                .then().statusCode(200);

        // Zone not found
        given().when().get(BASE + "/dnsZones/example.com" + API)
                .then().statusCode(404);

        // Records also deleted
        given().when().get(BASE + "/dnsZones/example.com/CNAME/alias" + API)
                .then().statusCode(404);
    }

    @Test
    void privateDnsZoneAndRecordSetsLifecycle() {
        String zoneBody = """
                {
                  "location": "global",
                  "tags": {"project": "floci"}
                }
                """;

        // 1. Create Private DNS Zone
        given().contentType("application/json").body(zoneBody)
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net" + API)
                .then().statusCode(201)
                .body("name", equalTo("privatelink.blob.core.windows.net"))
                .body("type", equalTo("Microsoft.Network/privateDnsZones"))
                .body("location", equalTo("global"))
                .body("tags.project", equalTo("floci"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.numberOfRecordSets", equalTo(1))
                .body("properties.numberOfVirtualNetworkLinks", equalTo(0))
                .body("properties.maxNumberOfVirtualNetworkLinks", equalTo(1000))
                .body("properties.nameServers", equalTo(null));

        // 2. Default SOA record is seeded (no NS root for private zones)
        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/SOA/@" + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/privateDnsZones/SOA"))
                .body("properties.SOARecord.host", equalTo("azureprivatedns.net."));

        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/NS/@" + API)
                .then().statusCode(404);

        // 3. Create A record
        String etag = given().contentType("application/json")
                .body("""
                      { "properties": { "ttl": 10, "aRecords": [{"ipv4Address": "10.0.0.4"}] } }
                      """)
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/A/myaccount" + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/privateDnsZones/A"))
                .body("properties.fqdn", equalTo("myaccount.privatelink.blob.core.windows.net."))
                .body("properties.ARecords[0].ipv4Address", equalTo("10.0.0.4"))
                .extract().path("etag");

        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net" + API)
                .then().statusCode(200)
                .body("properties.numberOfRecordSets", equalTo(2));

        // 4. ETag concurrency
        given().contentType("application/json").body("{\"properties\":{\"ttl\":10}}")
                .header("If-Match", "\"wrong\"")
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/A/myaccount" + API)
                .then().statusCode(412);

        given().contentType("application/json").body("{\"properties\":{\"ttl\":10}}")
                .header("If-None-Match", "*")
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/A/myaccount" + API)
                .then().statusCode(412);

        // 5. PTR record (private-DNS specific type)
        given().contentType("application/json")
                .body("""
                      { "properties": { "ttl": 3600, "ptrRecords": [{"ptrdname": "host.contoso.com."}] } }
                      """)
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/PTR/4" + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/privateDnsZones/PTR"));

        // 6. NS is not a valid private-DNS record type -> not found via dispatch
        given().contentType("application/json").body("{\"properties\":{\"ttl\":3600}}")
                .when().put(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/NS/sub" + API)
                .then().statusCode(404);

        // 7. List all record sets (SOA@, A/myaccount, PTR/4)
        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/recordsets" + API)
                .then().statusCode(200)
                .body("value", hasSize(3));

        // 8. Root SOA cannot be deleted
        given().when().delete(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/SOA/@" + API)
                .then().statusCode(400)
                .body("error.code", equalTo("BadRequest"));

        // 9. Delete A record -> count back to 1
        given().when().delete(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/A/myaccount" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net" + API)
                .then().statusCode(200)
                .body("properties.numberOfRecordSets", equalTo(2)); // SOA@ + PTR/4

        // 10. Delete zone cascades records
        given().when().delete(BASE + "/privateDnsZones/privatelink.blob.core.windows.net" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/privateDnsZones/privatelink.blob.core.windows.net/PTR/4" + API)
                .then().statusCode(404);
    }

    @Test
    void privateDnsZoneVirtualNetworkLinkLifecycle() {
        given().contentType("application/json").body("{\"location\":\"global\"}")
                .when().put(BASE + "/privateDnsZones/contoso.internal" + API)
                .then().statusCode(201);

        String linkBody = """
                {
                  "location": "global",
                  "properties": {
                    "registrationEnabled": false,
                    "virtualNetwork": {
                      "id": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/virtualNetworks/vnet1"
                    }
                  }
                }
                """;

        given().contentType("application/json").body(linkBody)
                .when().put(BASE + "/privateDnsZones/contoso.internal/virtualNetworkLinks/link1" + API)
                .then().statusCode(201)
                .body("name", equalTo("link1"))
                .body("type", equalTo("Microsoft.Network/privateDnsZones/virtualNetworkLinks"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.virtualNetworkLinkState", equalTo("Completed"))
                .body("properties.registrationEnabled", equalTo(false));

        given().when().get(BASE + "/privateDnsZones/contoso.internal" + API)
                .then().statusCode(200)
                .body("properties.numberOfVirtualNetworkLinks", equalTo(1));

        given().when().get(BASE + "/privateDnsZones/contoso.internal/virtualNetworkLinks" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("link1"));

        given().when().delete(BASE + "/privateDnsZones/contoso.internal/virtualNetworkLinks/link1" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/privateDnsZones/contoso.internal" + API)
                .then().statusCode(200)
                .body("properties.numberOfVirtualNetworkLinks", equalTo(0));
    }

    @Test
    void privateEndpointLifecycleAndNicSynthesis() {
        createTestSubnet("pe-subnet");
        String peBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "subnet": {
                      "id": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/virtualNetworks/vnet1/subnets/pe-subnet"
                    },
                    "privateLinkServiceConnections": [
                      {
                        "name": "conn1",
                        "properties": {
                          "privateLinkServiceId": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Storage/storageAccounts/sa1",
                          "groupIds": ["blob"]
                        }
                      }
                    ]
                  }
                }
                """;

        String nicId = given().contentType("application/json").body(peBody)
                .when().put(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(201)
                .body("name", equalTo("pe1"))
                .body("type", equalTo("Microsoft.Network/privateEndpoints"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.privateLinkServiceConnections[0].id",
                        equalTo("/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/privateEndpoints/pe1/privateLinkServiceConnections/conn1"))
                .body("properties.privateLinkServiceConnections[0].properties.privateLinkServiceConnectionState.status", equalTo("Approved"))
                .body("properties.privateLinkServiceConnections[0].properties.privateLinkServiceConnectionState.actionsRequired", equalTo("None"))
                .body("properties.networkInterfaces[0].id", Matchers.notNullValue())
                .extract().path("properties.networkInterfaces[0].id");

        // Synthesized NIC is retrievable and carries a private IP
        String nicTail = nicId.substring(nicId.indexOf("/providers/Microsoft.Network/") + "/providers/Microsoft.Network/".length());
        given().when().get(BASE + "/" + nicTail + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/networkInterfaces"))
                .body("properties.ipConfigurations[0].properties.privateIPAddress", equalTo("10.10.1.4"));

        // Private DNS zone group
        given().contentType("application/json")
                .body("""
                      {
                        "properties": {
                          "privateDnsZoneConfigs": [
                            {
                              "name": "config1",
                              "properties": {
                                "privateDnsZoneId": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/privateDnsZones/privatelink.blob.core.windows.net"
                              }
                            }
                          ]
                        }
                      }
                      """)
                .when().put(BASE + "/privateEndpoints/pe1/privateDnsZoneGroups/default" + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/privateEndpoints/privateDnsZoneGroups"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.privateDnsZoneConfigs[0].properties.privateDnsZoneId", Matchers.notNullValue());

        given().when().get(BASE + "/privateEndpoints/pe1/privateDnsZoneGroups" + API)
                .then().statusCode(200)
                .body("value", hasSize(1));

        // Delete endpoint cascades NIC + zone group
        given().when().delete(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/" + nicTail + API)
                .then().statusCode(404);

        given().when().get(BASE + "/privateEndpoints/pe1/privateDnsZoneGroups/default" + API)
                .then().statusCode(404);
    }

    @Test
    void privateLinkServiceSynthesizesAlias() {
        String plsBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "loadBalancerFrontendIpConfigurations": [
                      {"id": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/loadBalancers/lb/frontendIPConfigurations/fe"}
                    ]
                  }
                }
                """;

        given().contentType("application/json").body(plsBody)
                .when().put(BASE + "/privateLinkServices/pls1" + API)
                .then().statusCode(200)
                .body("name", equalTo("pls1"))
                .body("type", equalTo("Microsoft.Network/privateLinkServices"))
                .body("properties.provisioningState", equalTo("Succeeded"))
                .body("properties.alias", Matchers.notNullValue());

        given().when().get(BASE + "/privateLinkServices" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].name", equalTo("pls1"));
    }

    @Test
    void privateEndpointUpdateReusesNicAndDoesNotLeak() {
        String peBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "privateLinkServiceConnections": [
                      {"name": "conn1", "properties": {
                        "privateLinkServiceId": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Storage/storageAccounts/sa1",
                        "groupIds": ["blob"]}}
                    ]
                  }
                }
                """;

        // Create (201), then update twice (200) — Azure keeps a single stable NIC.
        String firstNic = given().contentType("application/json").body(peBody)
                .when().put(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(201)
                .extract().path("properties.networkInterfaces[0].id");

        for (int i = 0; i < 2; i++) {
            given().contentType("application/json").body(peBody)
                    .when().put(BASE + "/privateEndpoints/pe1" + API)
                    .then().statusCode(200)
                    .body("properties.networkInterfaces[0].id", equalTo(firstNic));
        }

        // Exactly one synthesized NIC exists — no per-update leak.
        given().when().get(BASE + "/networkInterfaces" + API)
                .then().statusCode(200)
                .body("value", hasSize(1))
                .body("value[0].id", equalTo(firstNic));

        // Cascade delete removes it — nothing orphaned.
        given().when().delete(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/networkInterfaces" + API)
                .then().statusCode(200)
                .body("value", hasSize(0));

        given().when().get(BASE + "/privateEndpoints" + API)
                .then().statusCode(200)
                .body("value", hasSize(0));
    }

    @Test
    void loadBalancerEchoesSkuAndSynthesizesFrontendIds() {
        String lbBody = """
                {
                  "location": "eastus",
                  "sku": {"name": "Standard", "tier": "Regional"},
                  "properties": {
                    "frontendIPConfigurations": [
                      {"name": "internal", "properties": {"subnet": {"id": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Network/virtualNetworks/vnet1/subnets/sub1"}}}
                    ],
                    "loadBalancingRules": [
                      {"name": "rule1", "properties": {"protocol": "Tcp", "frontendPort": 80, "backendPort": 8080}}
                    ]
                  }
                }
                """;

        String lbId = BASE.replace("/subscriptions", "/subscriptions") + "/loadBalancers/lb1";
        given().contentType("application/json").body(lbBody)
                .when().put(BASE + "/loadBalancers/lb1" + API)
                .then().statusCode(200)
                .body("sku.name", equalTo("Standard"))
                .body("sku.tier", equalTo("Regional"))
                .body("properties.frontendIPConfigurations[0].id",
                        equalTo(lbId + "/frontendIPConfigurations/internal"))
                .body("properties.frontendIPConfigurations[0].properties.privateIPAllocationMethod",
                        equalTo("Dynamic"))
                .body("properties.frontendIPConfigurations[0].properties.provisioningState",
                        equalTo("Succeeded"))
                .body("properties.loadBalancingRules[0].id", equalTo(lbId + "/loadBalancingRules/rule1"))
                .body("properties.provisioningState", equalTo("Succeeded"));

        given().when().get(BASE + "/loadBalancers/lb1" + API)
                .then().statusCode(200)
                .body("sku.name", equalTo("Standard"));
    }

    @Test
    void loadBalancerBackendAddressPoolChildEndpointSyncsWithParent() {
        given().contentType("application/json")
                .body("{\"location\": \"eastus\", \"sku\": {\"name\": \"Standard\"}, \"properties\": {}}")
                .when().put(BASE + "/loadBalancers/lb1" + API)
                .then().statusCode(200);

        given().contentType("application/json").body("{\"properties\": {}}")
                .when().put(BASE + "/loadBalancers/lb1/backendAddressPools/pool1" + API)
                .then().statusCode(200)
                .body("name", equalTo("pool1"))
                .body("id", equalTo(BASE + "/loadBalancers/lb1/backendAddressPools/pool1"))
                .body("properties.provisioningState", equalTo("Succeeded"));

        given().when().get(BASE + "/loadBalancers/lb1/backendAddressPools/pool1" + API)
                .then().statusCode(200)
                .body("name", equalTo("pool1"));

        given().when().get(BASE + "/loadBalancers/lb1/backendAddressPools" + API)
                .then().statusCode(200)
                .body("value", hasSize(1));

        given().when().get(BASE + "/loadBalancers/lb1" + API)
                .then().statusCode(200)
                .body("properties.backendAddressPools[0].name", equalTo("pool1"));

        given().when().delete(BASE + "/loadBalancers/lb1/backendAddressPools/pool1" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/loadBalancers/lb1/backendAddressPools/pool1" + API)
                .then().statusCode(404);

        given().when().get(BASE + "/loadBalancers/lb1" + API)
                .then().statusCode(200)
                .body("properties.backendAddressPools", hasSize(0));
    }

    @Test
    void networkSecurityGroupSynthesizesRuleIdsAndDefaultRules() {
        String nsgBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "securityRules": [
                      {"name": "allow-https", "properties": {
                        "protocol": "Tcp", "sourcePortRange": "*", "destinationPortRange": "443",
                        "sourceAddressPrefix": "*", "destinationAddressPrefix": "*",
                        "access": "Allow", "priority": 100, "direction": "Inbound"}}
                    ]
                  }
                }
                """;

        given().contentType("application/json").body(nsgBody)
                .when().put(BASE + "/networkSecurityGroups/nsg1" + API)
                .then().statusCode(200)
                .body("properties.securityRules[0].id",
                        equalTo(BASE + "/networkSecurityGroups/nsg1/securityRules/allow-https"))
                .body("properties.securityRules[0].properties.provisioningState", equalTo("Succeeded"))
                .body("properties.defaultSecurityRules", hasSize(6))
                .body("properties.defaultSecurityRules[0].name", equalTo("AllowVnetInBound"))
                .body("properties.defaultSecurityRules[0].id",
                        equalTo(BASE + "/networkSecurityGroups/nsg1/defaultSecurityRules/AllowVnetInBound"))
                .body("properties.defaultSecurityRules[2].properties.access", equalTo("Deny"))
                .body("properties.defaultSecurityRules[2].properties.priority", equalTo(65500));

        given().when().get(BASE + "/networkSecurityGroups/nsg1/defaultSecurityRules" + API)
                .then().statusCode(200)
                .body("value", hasSize(6));

        given().when().get(BASE + "/networkSecurityGroups/nsg1/defaultSecurityRules/DenyAllInBound" + API)
                .then().statusCode(200)
                .body("properties.direction", equalTo("Inbound"));
    }

    @Test
    void networkSecurityRuleChildEndpointSyncsWithParent() {
        given().contentType("application/json").body("{\"location\": \"eastus\", \"properties\": {}}")
                .when().put(BASE + "/networkSecurityGroups/nsg1" + API)
                .then().statusCode(200);

        String ruleBody = """
                {"properties": {
                  "protocol": "Tcp", "sourcePortRange": "*", "destinationPortRange": "22",
                  "sourceAddressPrefix": "10.0.0.0/8", "destinationAddressPrefix": "*",
                  "access": "Allow", "priority": 200, "direction": "Inbound"}}
                """;

        given().contentType("application/json").body(ruleBody)
                .when().put(BASE + "/networkSecurityGroups/nsg1/securityRules/allow-ssh" + API)
                .then().statusCode(200)
                .body("name", equalTo("allow-ssh"))
                .body("id", equalTo(BASE + "/networkSecurityGroups/nsg1/securityRules/allow-ssh"))
                .body("properties.priority", equalTo(200));

        given().when().get(BASE + "/networkSecurityGroups/nsg1" + API)
                .then().statusCode(200)
                .body("properties.securityRules[0].name", equalTo("allow-ssh"));

        given().when().delete(BASE + "/networkSecurityGroups/nsg1/securityRules/allow-ssh" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/networkSecurityGroups/nsg1/securityRules/allow-ssh" + API)
                .then().statusCode(404);
    }

    @Test
    void applicationGatewayEchoesChildIdsAndSynthesizesAbsentOnes() {
        String agwId = BASE + "/applicationGateways/agw1";
        String agwBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "sku": {"name": "Standard_v2", "tier": "Standard_v2", "capacity": 1},
                    "frontendPorts": [
                      {"name": "port80", "properties": {"port": 80}}
                    ],
                    "httpListeners": [
                      {"name": "listener1",
                       "id": "%s/httpListeners/listener1",
                       "properties": {
                         "frontendIPConfiguration": {"id": "%s/frontendIPConfigurations/feip"},
                         "frontendPort": {"id": "%s/frontendPorts/port80"},
                         "protocol": "Http"}}
                    ]
                  }
                }
                """.formatted(agwId, agwId, agwId);

        given().contentType("application/json").body(agwBody)
                .when().put(BASE + "/applicationGateways/agw1" + API)
                .then().statusCode(200)
                .body("properties.sku.name", equalTo("Standard_v2"))
                .body("properties.frontendPorts[0].id", equalTo(agwId + "/frontendPorts/port80"))
                .body("properties.httpListeners[0].id", equalTo(agwId + "/httpListeners/listener1"))
                .body("properties.httpListeners[0].properties.frontendPort.id",
                        equalTo(agwId + "/frontendPorts/port80"))
                .body("properties.operationalState", equalTo("Running"))
                .body("properties.provisioningState", equalTo("Succeeded"));
    }

    @Test
    void aResourceGroupNamedUnknownListsOnlyItsOwnDnsZones() {
        String inUnknown = "/subscriptions/" + SUB + "/resourceGroups/unknown/providers/Microsoft.Network";
        String zone = "{\"location\":\"global\"}";
        given().contentType("application/json").body(zone)
                .when().put(BASE + "/dnsZones/elsewhere.example" + API).then().statusCode(201);
        given().contentType("application/json").body(zone)
                .when().put(inUnknown + "/dnsZones/inunknown.example" + API).then().statusCode(201);
        given().contentType("application/json").body(zone)
                .when().put(BASE + "/privateDnsZones/elsewhere.internal" + API).then().statusCode(201);
        given().contentType("application/json").body(zone)
                .when().put(inUnknown + "/privateDnsZones/inunknown.internal" + API).then().statusCode(201);

        given().when().get(inUnknown + "/dnsZones" + API)
                .then().statusCode(200)
                .body("value.name", contains("inunknown.example"));
        given().when().get(inUnknown + "/privateDnsZones" + API)
                .then().statusCode(200)
                .body("value.name", contains("inunknown.internal"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.Network/dnsZones" + API)
                .then().statusCode(200)
                .body("value.name", containsInAnyOrder("elsewhere.example", "inunknown.example"));
    }

    @Test
    void aPrivateEndpointPutWithADifferentlyCasedTypeUpdatesItAndKeepsItsNic() {
        String peBody = """
                {
                  "location": "eastus",
                  "properties": {
                    "privateLinkServiceConnections": [
                      {"name": "conn1", "properties": {
                        "privateLinkServiceId": "/subscriptions/test-sub-net/resourceGroups/test-rg-net/providers/Microsoft.Storage/storageAccounts/sa1",
                        "groupIds": ["blob"]}}
                    ]
                  }
                }
                """;

        String nic = given().contentType("application/json").body(peBody)
                .when().put(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(201)
                .extract().path("properties.networkInterfaces[0].id");

        given().contentType("application/json").body(peBody)
                .when().put(BASE + "/privateendpoints/pe1" + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/privateEndpoints"))
                .body("properties.networkInterfaces[0].id", equalTo(nic));

        given().when().get(BASE + "/privateEndpoints/pe1" + API)
                .then().statusCode(200)
                .body("properties.networkInterfaces[0].id", equalTo(nic));

        given().when().get(BASE + "/networkInterfaces" + API)
                .then().statusCode(200)
                .body("value", hasSize(1));
    }

    @Test
    void deletingAVirtualNetworkThroughADifferentlyCasedTypeRemovesItsSubnets() {
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"addressSpace\":{\"addressPrefixes\":[\"10.20.0.0/16\"]}}}")
                .when().put(BASE + "/virtualNetworks/vnet2" + API)
                .then().statusCode(200);
        given().contentType("application/json").body("{\"properties\":{\"addressPrefix\":\"10.20.1.0/24\"}}")
                .when().put(BASE + "/virtualNetworks/vnet2/subnets/default" + API)
                .then().statusCode(200);

        given().when().delete(BASE + "/virtualnetworks/vnet2" + API)
                .then().statusCode(200);

        given().when().get(BASE + "/virtualNetworks/vnet2/subnets/default" + API)
                .then().statusCode(404);
    }

    /**
     * Azure answers with a lowercase {@code dnszones} segment in the type and id of public DNS zones and their record
     * sets, whatever casing the request used, and with the record type in upper case. Clients rely on it: external-dns
     * strips {@code Microsoft.Network/dnszones/} from a record set's type to get the record type.
     */
    @Test
    void publicDnsZonesAndRecordSetsAnswerWithAzuresLowerCaseDnszonesType() {
        String zone = BASE + "/dnsZones/types.example";
        String zoneId = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.Network/dnszones/types.example";

        given().contentType("application/json").body("{\"location\":\"global\"}")
                .when().put(zone + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/dnszones"))
                .body("id", equalTo(zoneId));
        given().when().get(zone + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/dnszones"))
                .body("id", equalTo(zoneId));
        given().when().get(BASE + "/dnsZones" + API)
                .then().statusCode(200)
                .body("value.find { it.name == 'types.example' }.type", equalTo("Microsoft.Network/dnszones"))
                .body("value.find { it.name == 'types.example' }.id", equalTo(zoneId));

        // the returned id addresses the zone, as clients reuse it
        given().when().get(zoneId + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/dnszones"));

        // a record type in lower case in the path still answers with the upper-case record type
        String recordBody = "{\"properties\":{\"TTL\":300,\"ARecords\":[{\"ipv4Address\":\"192.0.2.10\"}]}}";
        given().contentType("application/json").body(recordBody)
                .when().put(zone + "/a/www" + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/dnszones/A"))
                .body("id", equalTo(zoneId + "/A/www"));
        given().contentType("application/json").body(recordBody)
                .when().put(zone + "/A/www" + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/dnszones/A"))
                .body("id", equalTo(zoneId + "/A/www"));
        given().when().get(zoneId + "/A/www" + API)
                .then().statusCode(200)
                .body("type", equalTo("Microsoft.Network/dnszones/A"));
        given().contentType("application/json")
                .body("{\"properties\":{\"TTL\":300,\"TXTRecords\":[{\"value\":[\"owner=test\"]}]}}")
                .when().put(zone + "/TXT/www" + API)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.Network/dnszones/TXT"));

        for (String list : new String[] {"/all", "/recordsets"}) {
            given().when().get(zone + list + API)
                    .then().statusCode(200)
                    .body("value.type", containsInAnyOrder("Microsoft.Network/dnszones/SOA",
                            "Microsoft.Network/dnszones/NS", "Microsoft.Network/dnszones/A",
                            "Microsoft.Network/dnszones/TXT"))
                    .body("value.find { it.type == 'Microsoft.Network/dnszones/SOA' }.id",
                            equalTo(zoneId + "/SOA/@"));
        }
        given().when().get(zone + "/A" + API)
                .then().statusCode(200)
                .body("value.type", contains("Microsoft.Network/dnszones/A"));
        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG + "/resources" + API)
                .then().statusCode(200)
                .body("value.find { it.name == 'types.example' }.type", equalTo("Microsoft.Network/dnszones"));
    }

    @Test
    void theDefaultRootRecordSetsCannotBeDeletedThroughALowerCaseRecordType() {
        given().contentType("application/json").body("{\"location\":\"global\"}")
                .when().put(BASE + "/dnsZones/casing.example" + API)
                .then().statusCode(201);
        given().contentType("application/json").body("{\"location\":\"global\"}")
                .when().put(BASE + "/privateDnsZones/casing.internal" + API)
                .then().statusCode(201);

        for (String record : new String[] {"/dnsZones/casing.example/soa/@", "/dnsZones/casing.example/ns/@",
                "/privateDnsZones/casing.internal/soa/@"}) {
            given().when().delete(BASE + record + API)
                    .then().statusCode(400)
                    .body("error.code", equalTo("BadRequest"));
        }

        given().when().get(BASE + "/dnsZones/casing.example/SOA/@" + API).then().statusCode(200);
        given().when().get(BASE + "/dnsZones/casing.example/NS/@" + API).then().statusCode(200);
        given().when().get(BASE + "/privateDnsZones/casing.internal/SOA/@" + API).then().statusCode(200);
    }
}
